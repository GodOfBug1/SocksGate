package main

import (
	"context"
	"crypto/subtle"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"
)

const (
	socksVersion         = 0x05
	authNone             = 0x00
	authUserPass         = 0x02
	authNoAcceptable     = 0xFF
	authSubnegVersion    = 0x01
	authStatusOK         = 0x00
	authStatusFail       = 0x01
	cmdConnect           = 0x01
	cmdUDPAssociate      = 0x03
	atypIPv4             = 0x01
	atypDomain           = 0x03
	atypIPv6             = 0x04
	repSucceeded         = 0x00
	repGeneralFailure    = 0x01
	repConnectionRefused = 0x05
	repCmdNotSupported   = 0x07
	repAtypNotSupported  = 0x08
)

type Socks5Server struct {
	listener net.Listener
	stack    *NetStack
	username string
	password string

	activeConns atomic.Int64
	bytesIn     atomic.Int64
	bytesOut    atomic.Int64

	connsMu sync.Mutex
	conns   map[net.Conn]struct{}
	wg      sync.WaitGroup
}

func StartSocks5Server(listenAddr string, stack *NetStack, username, password string) (*Socks5Server, error) {
	ln, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return nil, err
	}
	srv := &Socks5Server{
		listener: ln,
		stack:    stack,
		username: username,
		password: password,
		conns:    make(map[net.Conn]struct{}),
	}
	srv.wg.Add(1)
	go srv.acceptLoop()
	return srv, nil
}

func (s *Socks5Server) Addr() net.Addr {
	return s.listener.Addr()
}

func (s *Socks5Server) Close() error {
	err := s.listener.Close()
	s.connsMu.Lock()
	for c := range s.conns {
		_ = c.Close()
	}
	s.connsMu.Unlock()
	s.wg.Wait()
	return err
}

func (s *Socks5Server) Stats() (active int64, totalIn int64, totalOut int64) {
	return s.activeConns.Load(), s.bytesIn.Load(), s.bytesOut.Load()
}

func (s *Socks5Server) acceptLoop() {
	defer s.wg.Done()
	for {
		conn, err := s.listener.Accept()
		if err != nil {
			return
		}
		s.wg.Add(1)
		go func(c net.Conn) {
			defer s.wg.Done()
			s.handleClient(c)
		}(conn)
	}
}

func (s *Socks5Server) handleClient(client net.Conn) {
	s.activeConns.Add(1)
	s.connsMu.Lock()
	s.conns[client] = struct{}{}
	s.connsMu.Unlock()
	defer func() {
		s.connsMu.Lock()
		delete(s.conns, client)
		s.connsMu.Unlock()
		s.activeConns.Add(-1)
		_ = client.Close()
	}()

	_ = client.SetDeadline(time.Now().Add(30 * time.Second))

	var hdr [2]byte
	if _, err := io.ReadFull(client, hdr[:]); err != nil {
		return
	}
	if hdr[0] != socksVersion {
		return
	}
	nMethods := int(hdr[1])
	methods := make([]byte, nMethods)
	if _, err := io.ReadFull(client, methods); err != nil {
		return
	}

	requireAuth := s.username != "" || s.password != ""
	if requireAuth {
		if !containsByte(methods, authUserPass) {
			_, _ = client.Write([]byte{socksVersion, authNoAcceptable})
			return
		}
		if _, err := client.Write([]byte{socksVersion, authUserPass}); err != nil {
			return
		}
		var subHdr [2]byte
		if _, err := io.ReadFull(client, subHdr[:]); err != nil {
			return
		}
		uBytes := make([]byte, int(subHdr[1]))
		if _, err := io.ReadFull(client, uBytes); err != nil {
			return
		}
		var pLenBuf [1]byte
		if _, err := io.ReadFull(client, pLenBuf[:]); err != nil {
			return
		}
		pBytes := make([]byte, int(pLenBuf[0]))
		if _, err := io.ReadFull(client, pBytes); err != nil {
			return
		}

		valid := subHdr[0] == authSubnegVersion &&
			subtle.ConstantTimeCompare(uBytes, []byte(s.username)) == 1 &&
			subtle.ConstantTimeCompare(pBytes, []byte(s.password)) == 1
		if !valid {
			_, _ = client.Write([]byte{authSubnegVersion, authStatusFail})
			log.Printf("WARN SOCKS5 authentication failed")
			return
		}
		if _, err := client.Write([]byte{authSubnegVersion, authStatusOK}); err != nil {
			return
		}
	} else {
		if !containsByte(methods, authNone) {
			_, _ = client.Write([]byte{socksVersion, authNoAcceptable})
			return
		}
		if _, err := client.Write([]byte{socksVersion, authNone}); err != nil {
			return
		}
	}

	var reqHdr [4]byte
	if _, err := io.ReadFull(client, reqHdr[:]); err != nil {
		return
	}
	if reqHdr[0] != socksVersion {
		return
	}
	cmd := reqHdr[1]
	atyp := reqHdr[3]

	targetHost, targetPort, err := readSocksAddr(client, atyp)
	if err != nil {
		_ = sendSocksReply(client, repAtypNotSupported, nil)
		return
	}

	switch cmd {
	case cmdConnect:
		s.handleConnect(client, targetHost, targetPort)
	case cmdUDPAssociate:
		s.handleUDPAssociate(client)
	default:
		_ = sendSocksReply(client, repCmdNotSupported, nil)
	}
}

func (s *Socks5Server) handleConnect(client net.Conn, targetHost string, targetPort uint16) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	remote, err := s.stack.DialTCP(ctx, targetHost, targetPort)
	cancel()
	if err != nil {
		log.Printf("WARN CONNECT %s:%d failed: %v", targetHost, targetPort, err)
		_ = sendSocksReply(client, repConnectionRefused, nil)
		return
	}
	defer remote.Close()

	_ = client.SetDeadline(time.Time{})
	if err := sendSocksReply(client, repSucceeded, nil); err != nil {
		return
	}

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		s.copyCount(remote, client, true)
		if cw, ok := remote.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
	}()
	s.copyCount(client, remote, false)
	if cw, ok := client.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	}
	wg.Wait()
}

type udpFlow struct {
	conn       net.Conn
	lastActive atomic.Int64
}

func (s *Socks5Server) handleUDPAssociate(ctrl net.Conn) {
	_ = ctrl.SetDeadline(time.Time{})

	host, _, err := net.SplitHostPort(ctrl.LocalAddr().String())
	if err != nil || host == "" || host == "0.0.0.0" || host == "::" {
		host = "127.0.0.1"
	}
	network := "udp4"
	if ip := net.ParseIP(host); ip != nil && ip.To4() == nil {
		network = "udp6"
	}
	udpConn, err := net.ListenPacket(network, net.JoinHostPort(host, "0"))
	if err != nil {
		_ = sendSocksReply(ctrl, repGeneralFailure, nil)
		return
	}
	defer udpConn.Close()

	if uc, ok := udpConn.(*net.UDPConn); ok {
		_ = uc.SetReadBuffer(2 * 1024 * 1024)
		_ = uc.SetWriteBuffer(2 * 1024 * 1024)
	}

	udpAddr, _ := udpConn.LocalAddr().(*net.UDPAddr)
	if err := sendSocksReply(ctrl, repSucceeded, udpAddr); err != nil {
		return
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	// Monitor control TCP socket; when closed, tear down UDP associate
	go func() {
		var tmp [1]byte
		_, _ = ctrl.Read(tmp[:])
		cancel()
		_ = udpConn.Close()
	}()

	type peerKey struct {
		client string
		target string
	}
	var mu sync.Mutex
	flows := make(map[peerKey]*udpFlow)
	defer func() {
		mu.Lock()
		for _, f := range flows {
			_ = f.conn.Close()
		}
		mu.Unlock()
	}()

	buf := make([]byte, 64*1024)
	for {
		n, srcAddr, err := udpConn.ReadFrom(buf)
		if err != nil {
			return
		}
		if n < 10 {
			continue
		}
		if buf[2] != 0x00 { // FRAG must be 0
			continue
		}
		dstHost, dstPort, hdrLen, err := parseSocksAddrBytes(buf[3:n])
		if err != nil {
			continue
		}
		payload := buf[3+hdrLen : n]
		s.bytesOut.Add(int64(len(payload)))

		key := peerKey{
			client: srcAddr.String(),
			target: fmt.Sprintf("%s:%d", dstHost, dstPort),
		}

		mu.Lock()
		flow, exists := flows[key]
		mu.Unlock()

		if !exists {
			dialCtx, dialCancel := context.WithTimeout(ctx, 5*time.Second)
			c, resolvedIP, dialErr := s.stack.DialUDPResolved(dialCtx, dstHost, dstPort)
			dialCancel()
			if dialErr != nil {
				log.Printf("WARN UDP %s:%d failed: %v", dstHost, dstPort, dialErr)
				continue
			}

			newFlow := &udpFlow{conn: c}
			newFlow.lastActive.Store(time.Now().UnixNano())

			mu.Lock()
			if existing, ok := flows[key]; ok {
				flow = existing
				mu.Unlock()
				_ = c.Close()
			} else {
				flows[key] = newFlow
				flow = newFlow
				mu.Unlock()

				ip4 := resolvedIP.As4()
				replyHdr := []byte{
					0x00, 0x00, 0x00, atypIPv4,
					ip4[0], ip4[1], ip4[2], ip4[3],
					byte(dstPort >> 8), byte(dstPort & 0xFF),
				}
				clientUDPAddr := srcAddr
				go func(f *udpFlow, hdr []byte, replyTo net.Addr, k peerKey) {
					defer func() {
						_ = f.conn.Close()
						mu.Lock()
						if flows[k] == f {
							delete(flows, k)
						}
						mu.Unlock()
					}()
					rbuf := make([]byte, 64*1024)
					for {
						_ = f.conn.SetReadDeadline(time.Now().Add(30 * time.Second))
						rn, rerr := f.conn.Read(rbuf)
						if rerr != nil {
							if ne, ok := rerr.(net.Error); ok && ne.Timeout() && ctx.Err() == nil {
								last := time.Unix(0, f.lastActive.Load())
								if time.Since(last) < 5*time.Minute {
									continue
								}
							}
							return
						}
						f.lastActive.Store(time.Now().UnixNano())
						s.bytesIn.Add(int64(rn))
						pkt := make([]byte, len(hdr)+rn)
						copy(pkt, hdr)
						copy(pkt[len(hdr):], rbuf[:rn])
						_, _ = udpConn.WriteTo(pkt, replyTo)
					}
				}(newFlow, replyHdr, clientUDPAddr, key)
			}
		}

		flow.lastActive.Store(time.Now().UnixNano())
		_ = flow.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		_, _ = flow.conn.Write(payload)
	}
}

func (s *Socks5Server) copyCount(dst io.Writer, src io.Reader, outbound bool) {
	buf := make([]byte, 32*1024)
	for {
		n, err := src.Read(buf)
		if n > 0 {
			wn, werr := dst.Write(buf[:n])
			if wn > 0 {
				if outbound {
					s.bytesOut.Add(int64(wn))
				} else {
					s.bytesIn.Add(int64(wn))
				}
			}
			if werr != nil {
				return
			}
		}
		if err != nil {
			return
		}
	}
}

func readSocksAddr(r io.Reader, atyp byte) (string, uint16, error) {
	var host string
	switch atyp {
	case atypIPv4:
		var addr [4]byte
		if _, err := io.ReadFull(r, addr[:]); err != nil {
			return "", 0, err
		}
		host = netip.AddrFrom4(addr).String()
	case atypDomain:
		var l [1]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return "", 0, err
		}
		d := make([]byte, int(l[0]))
		if _, err := io.ReadFull(r, d); err != nil {
			return "", 0, err
		}
		host = string(d)
	case atypIPv6:
		var addr [16]byte
		if _, err := io.ReadFull(r, addr[:]); err != nil {
			return "", 0, err
		}
		host = netip.AddrFrom16(addr).String()
	default:
		return "", 0, fmt.Errorf("unsupported ATYP %d", atyp)
	}
	var portBuf [2]byte
	if _, err := io.ReadFull(r, portBuf[:]); err != nil {
		return "", 0, err
	}
	return host, binary.BigEndian.Uint16(portBuf[:]), nil
}

func parseSocksAddrBytes(b []byte) (string, uint16, int, error) {
	if len(b) < 2 {
		return "", 0, 0, io.ErrUnexpectedEOF
	}
	atyp := b[0]
	pos := 1
	var host string
	switch atyp {
	case atypIPv4:
		if pos+4+2 > len(b) {
			return "", 0, 0, io.ErrUnexpectedEOF
		}
		var addr [4]byte
		copy(addr[:], b[pos:pos+4])
		host = netip.AddrFrom4(addr).String()
		pos += 4
	case atypDomain:
		dlen := int(b[pos])
		pos++
		if pos+dlen+2 > len(b) {
			return "", 0, 0, io.ErrUnexpectedEOF
		}
		host = string(b[pos : pos+dlen])
		pos += dlen
	case atypIPv6:
		if pos+16+2 > len(b) {
			return "", 0, 0, io.ErrUnexpectedEOF
		}
		var addr [16]byte
		copy(addr[:], b[pos:pos+16])
		host = netip.AddrFrom16(addr).String()
		pos += 16
	default:
		return "", 0, 0, fmt.Errorf("unsupported ATYP %d", atyp)
	}
	port := binary.BigEndian.Uint16(b[pos : pos+2])
	return host, port, pos + 2, nil
}

func sendSocksReply(w io.Writer, rep byte, bindAddr *net.UDPAddr) error {
	if bindAddr != nil {
		if ip4 := bindAddr.IP.To4(); ip4 != nil {
			reply := make([]byte, 10)
			reply[0] = socksVersion
			reply[1] = rep
			reply[2] = 0x00
			reply[3] = atypIPv4
			copy(reply[4:8], ip4)
			binary.BigEndian.PutUint16(reply[8:10], uint16(bindAddr.Port))
			_, err := w.Write(reply)
			return err
		}
		if ip16 := bindAddr.IP.To16(); ip16 != nil {
			reply := make([]byte, 22)
			reply[0] = socksVersion
			reply[1] = rep
			reply[2] = 0x00
			reply[3] = atypIPv6
			copy(reply[4:20], ip16)
			binary.BigEndian.PutUint16(reply[20:22], uint16(bindAddr.Port))
			_, err := w.Write(reply)
			return err
		}
	}
	reply := []byte{
		socksVersion,
		rep,
		0x00,
		atypIPv4,
		0, 0, 0, 0,
		0, 0,
	}
	_, err := w.Write(reply)
	return err
}

func containsByte(slice []byte, target byte) bool {
	for _, b := range slice {
		if b == target {
			return true
		}
	}
	return false
}
