package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"sync"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

type testRouter struct {
	client *NetStack
	peer   *stack.Stack
	peerEP *channel.Endpoint
}

func startTestTunnelPair(t *testing.T, clientIP, dnsIP, serverIP string) (*testRouter, context.CancelFunc) {
	t.Helper()

	clientNS, err := NewNetStack(clientIP, 1400, []string{dnsIP})
	if err != nil {
		t.Fatalf("NewNetStack: %v", err)
	}

	peerStack := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	sack := tcpip.TCPSACKEnabled(true)
	_ = peerStack.SetTransportProtocolOption(tcp.ProtocolNumber, &sack)

	peerEP := channel.New(1024, 1400, "")
	if err := peerStack.CreateNIC(1, peerEP); err != nil {
		t.Fatalf("peer CreateNIC: %v", err)
	}
	// Assign both serverIP and dnsIP to peer stack so it terminates both flows cleanly.
	for _, ipStr := range []string{serverIP, dnsIP} {
		ip4 := net.ParseIP(ipStr).To4()
		var b [4]byte
		copy(b[:], ip4)
		if err := peerStack.AddProtocolAddress(1, tcpip.ProtocolAddress{
			Protocol: ipv4.ProtocolNumber,
			AddressWithPrefix: tcpip.AddressWithPrefix{
				Address:   tcpip.AddrFrom4(b),
				PrefixLen: 32,
			},
		}, stack.AddressProperties{}); err != nil {
			t.Fatalf("peer AddProtocolAddress(%s): %v", ipStr, err)
		}
	}
	peerStack.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: 1},
	})

	ctx, cancel := context.WithCancel(context.Background())

	// Pump packets client -> peer
	go func() {
		for {
			pkt, ok := clientNS.ReadOutbound(ctx)
			if !ok {
				return
			}
			pb := stack.NewPacketBuffer(stack.PacketBufferOptions{
				Payload: buffer.MakeWithData(pkt),
			})
			peerEP.InjectInbound(ipv4.ProtocolNumber, pb)
			pb.DecRef()
		}
	}()

	// Pump packets peer -> client
	go func() {
		for {
			pb := peerEP.ReadContext(ctx)
			if pb == nil {
				return
			}
			v := pb.ToView()
			raw := make([]byte, v.Size())
			copy(raw, v.AsSlice())
			v.Release()
			pb.DecRef()
			clientNS.InjectInbound(raw)
		}
	}()

	// Start in-tunnel mock TCP echo server on serverIP:9000
	srv4 := net.ParseIP(serverIP).To4()
	var srvBytes [4]byte
	copy(srvBytes[:], srv4)
	tcpLn, err := gonet.ListenTCP(peerStack, tcpip.FullAddress{
		NIC:  1,
		Addr: tcpip.AddrFrom4(srvBytes),
		Port: 9000,
	}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("peer ListenTCP: %v", err)
	}
	go func() {
		<-ctx.Done()
		_ = tcpLn.Close()
	}()
	go func() {
		for {
			c, err := tcpLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	// Start in-tunnel mock UDP echo server on serverIP:9001
	udpLn, err := gonet.DialUDP(peerStack, &tcpip.FullAddress{
		NIC:  1,
		Addr: tcpip.AddrFrom4(srvBytes),
		Port: 9001,
	}, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("peer ListenUDP: %v", err)
	}
	go func() {
		<-ctx.Done()
		_ = udpLn.Close()
	}()
	go func() {
		buf := make([]byte, 4096)
		for {
			n, raddr, err := udpLn.ReadFrom(buf)
			if err != nil {
				return
			}
			_, _ = udpLn.WriteTo(buf[:n], raddr)
		}
	}()

	// Start in-tunnel mock DNS server on dnsIP:53 returning serverIP for example.test
	dns4 := net.ParseIP(dnsIP).To4()
	var dnsBytes [4]byte
	copy(dnsBytes[:], dns4)
	dnsLn, err := gonet.DialUDP(peerStack, &tcpip.FullAddress{
		NIC:  1,
		Addr: tcpip.AddrFrom4(dnsBytes),
		Port: 53,
	}, nil, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatalf("peer ListenUDP DNS: %v", err)
	}
	go func() {
		<-ctx.Done()
		_ = dnsLn.Close()
	}()
	go func() {
		buf := make([]byte, 1500)
		for {
			n, raddr, err := dnsLn.ReadFrom(buf)
			if err != nil {
				return
			}
			if n < 12 {
				continue
			}
			resp := buildMockDNSResponse(buf[:n], srv4)
			_, _ = dnsLn.WriteTo(resp, raddr)
		}
	}()

	t.Cleanup(func() {
		cancel()
		peerEP.Close()
		peerStack.Close()
		clientNS.Close()
	})

	return &testRouter{client: clientNS, peer: peerStack, peerEP: peerEP}, cancel
}

func buildMockDNSResponse(query []byte, answerIP []byte) []byte {
	resp := make([]byte, len(query)+16)
	copy(resp, query)
	resp[2] = 0x81
	resp[3] = 0x80
	binary.BigEndian.PutUint16(resp[6:8], 1) // ANCOUNT=1
	off := len(query)
	binary.BigEndian.PutUint16(resp[off:off+2], 0xC00C) // pointer to QNAME at offset 12
	binary.BigEndian.PutUint16(resp[off+2:off+4], 1)    // TYPE A
	binary.BigEndian.PutUint16(resp[off+4:off+6], 1)    // CLASS IN
	binary.BigEndian.PutUint32(resp[off+6:off+10], 60)  // TTL
	binary.BigEndian.PutUint16(resp[off+10:off+12], 4)  // RDLENGTH
	copy(resp[off+12:off+16], answerIP[:4])
	return resp
}

func socks5ConnectDial(t *testing.T, proxyAddr string, user, pass string, atyp byte, targetHost string, port uint16) net.Conn {
	t.Helper()
	conn, err := net.DialTimeout("tcp", proxyAddr, 3*time.Second)
	if err != nil {
		t.Fatalf("dial proxy: %v", err)
	}
	if user != "" || pass != "" {
		_, _ = conn.Write([]byte{0x05, 0x01, 0x02})
		var m [2]byte
		if _, err := io.ReadFull(conn, m[:]); err != nil || m[0] != 0x05 || m[1] != 0x02 {
			t.Fatalf("unexpected auth method reply: %v err=%v", m, err)
		}
		authReq := append([]byte{0x01, byte(len(user))}, []byte(user)...)
		authReq = append(authReq, byte(len(pass)))
		authReq = append(authReq, []byte(pass)...)
		_, _ = conn.Write(authReq)
		var ar [2]byte
		if _, err := io.ReadFull(conn, ar[:]); err != nil || ar[0] != 0x01 || ar[1] != 0x00 {
			t.Fatalf("auth failed: %v err=%v", ar, err)
		}
	} else {
		_, _ = conn.Write([]byte{0x05, 0x01, 0x00})
		var m [2]byte
		if _, err := io.ReadFull(conn, m[:]); err != nil || m[0] != 0x05 || m[1] != 0x00 {
			t.Fatalf("unexpected no-auth reply: %v err=%v", m, err)
		}
	}

	var req []byte
	req = append(req, 0x05, 0x01, 0x00, atyp)
	switch atyp {
	case atypIPv4:
		ip4 := net.ParseIP(targetHost).To4()
		req = append(req, ip4...)
	case atypDomain:
		req = append(req, byte(len(targetHost)))
		req = append(req, []byte(targetHost)...)
	}
	var pb [2]byte
	binary.BigEndian.PutUint16(pb[:], port)
	req = append(req, pb[:]...)
	_, _ = conn.Write(req)

	var respHdr [4]byte
	if _, err := io.ReadFull(conn, respHdr[:]); err != nil {
		t.Fatalf("read CONNECT reply header: %v", err)
	}
	if respHdr[1] != 0x00 {
		t.Fatalf("CONNECT failed status=%d", respHdr[1])
	}
	var tail [6]byte
	_, _ = io.ReadFull(conn, tail[:])
	return conn
}

func TestConcurrentSocks5ConnectAndDomainResolution(t *testing.T) {
	router, _ := startTestTunnelPair(t, "172.18.13.188", "172.16.0.4", "203.0.113.10")

	srv, err := StartSocks5Server("127.0.0.1:0", router.client, "", "")
	if err != nil {
		t.Fatalf("StartSocks5Server: %v", err)
	}
	defer srv.Close()

	const workers = 20
	var wg sync.WaitGroup
	errCh := make(chan error, workers)

	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			atyp := byte(atypIPv4)
			host := "203.0.113.10"
			if id%2 == 1 {
				atyp = atypDomain
				host = "example.test"
			}
			c := socks5ConnectDial(t, srv.Addr().String(), "", "", atyp, host, 9000)
			defer c.Close()

			msg := []byte(fmt.Sprintf("stream-%d-concurrent-gvisor-payload", id))
			if _, err := c.Write(msg); err != nil {
				errCh <- err
				return
			}
			reply := make([]byte, len(msg))
			if _, err := io.ReadFull(c, reply); err != nil {
				errCh <- err
				return
			}
			if !bytes.Equal(msg, reply) {
				errCh <- fmt.Errorf("mismatch: got %q want %q", reply, msg)
			}
		}(i)
	}
	wg.Wait()
	close(errCh)
	for e := range errCh {
		t.Fatal(e)
	}
}

func TestSocks5AuthAndUdpAssociate(t *testing.T) {
	router, _ := startTestTunnelPair(t, "10.8.0.2", "1.1.1.1", "198.51.100.20")

	srv, err := StartSocks5Server("127.0.0.1:0", router.client, "user1", "pass1")
	if err != nil {
		t.Fatalf("StartSocks5Server: %v", err)
	}
	defer srv.Close()

	// 1. Rejects NO_AUTH
	c1, err := net.Dial("tcp", srv.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	_, _ = c1.Write([]byte{0x05, 0x01, 0x00})
	var m1 [2]byte
	_, _ = io.ReadFull(c1, m1[:])
	_ = c1.Close()
	if m1[1] != 0xFF {
		t.Fatalf("expected 0xFF rejecting no-auth, got %x", m1[1])
	}

	// 2. Rejects bad password
	c2, err := net.Dial("tcp", srv.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	_, _ = c2.Write([]byte{0x05, 0x01, 0x02})
	var m2 [2]byte
	_, _ = io.ReadFull(c2, m2[:])
	_, _ = c2.Write([]byte{0x01, 5, 'u', 's', 'e', 'r', '1', 3, 'b', 'a', 'd'})
	var ar2 [2]byte
	_, _ = io.ReadFull(c2, ar2[:])
	_ = c2.Close()
	if ar2[1] != 0x01 {
		t.Fatalf("expected auth fail 0x01, got %x", ar2[1])
	}

	// 3. Accepts valid auth & UDP ASSOCIATE
	ctrl, err := net.Dial("tcp", srv.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer ctrl.Close()
	_, _ = ctrl.Write([]byte{0x05, 0x01, 0x02})
	var m3 [2]byte
	_, _ = io.ReadFull(ctrl, m3[:])
	_, _ = ctrl.Write([]byte{0x01, 5, 'u', 's', 'e', 'r', '1', 5, 'p', 'a', 's', 's', '1'})
	var ar3 [2]byte
	_, _ = io.ReadFull(ctrl, ar3[:])
	if ar3[1] != 0x00 {
		t.Fatalf("expected auth ok, got %x", ar3[1])
	}

	_, _ = ctrl.Write([]byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	var udpReply [10]byte
	if _, err := io.ReadFull(ctrl, udpReply[:]); err != nil {
		t.Fatalf("UDP ASSOCIATE reply: %v", err)
	}
	if udpReply[1] != 0x00 {
		t.Fatalf("UDP ASSOCIATE rejected: %d", udpReply[1])
	}
	relayPort := binary.BigEndian.Uint16(udpReply[8:10])
	relayIP := net.IPv4(udpReply[4], udpReply[5], udpReply[6], udpReply[7])

	uc, err := net.DialUDP("udp", nil, &net.UDPAddr{IP: relayIP, Port: int(relayPort)})
	if err != nil {
		t.Fatal(err)
	}
	defer uc.Close()

	pkt := []byte{
		0x00, 0x00, 0x00, 0x01,
		198, 51, 100, 20,
		byte(9001 >> 8), byte(9001 & 0xFF),
		'h', 'e', 'l', 'l', 'o', '-', 'u', 'd', 'p',
	}
	if _, err := uc.Write(pkt); err != nil {
		t.Fatal(err)
	}
	rbuf := make([]byte, 1024)
	_ = uc.SetReadDeadline(time.Now().Add(3 * time.Second))
	rn, err := uc.Read(rbuf)
	if err != nil {
		t.Fatalf("UDP relay read: %v", err)
	}
	if string(rbuf[10:rn]) != "hello-udp" {
		t.Fatalf("unexpected UDP payload: %q", rbuf[10:rn])
	}
}

func TestSocks5UdpAssociateQuicSizedAndDomain(t *testing.T) {
	router, _ := startTestTunnelPair(t, "10.8.0.2", "1.1.1.1", "198.51.100.20")

	srv, err := StartSocks5Server("127.0.0.1:0", router.client, "", "")
	if err != nil {
		t.Fatalf("StartSocks5Server: %v", err)
	}
	defer srv.Close()

	ctrl, err := net.Dial("tcp", srv.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer ctrl.Close()

	_, _ = ctrl.Write([]byte{0x05, 0x01, 0x00})
	var m [2]byte
	if _, err := io.ReadFull(ctrl, m[:]); err != nil || m[0] != 0x05 || m[1] != 0x00 {
		t.Fatalf("no-auth reply failed: %v err=%v", m, err)
	}

	_, _ = ctrl.Write([]byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	var udpReply [10]byte
	if _, err := io.ReadFull(ctrl, udpReply[:]); err != nil {
		t.Fatalf("UDP ASSOCIATE reply: %v", err)
	}
	if udpReply[1] != 0x00 {
		t.Fatalf("UDP ASSOCIATE rejected: %d", udpReply[1])
	}
	relayPort := binary.BigEndian.Uint16(udpReply[8:10])
	relayIP := net.IPv4(udpReply[4], udpReply[5], udpReply[6], udpReply[7])

	uc, err := net.DialUDP("udp", nil, &net.UDPAddr{IP: relayIP, Port: int(relayPort)})
	if err != nil {
		t.Fatal(err)
	}
	defer uc.Close()

	// 1. Multiple 1350-byte QUIC-sized datagrams
	for i := 0; i < 4; i++ {
		quicPayload := bytes.Repeat([]byte{byte('A' + i)}, 1350)
		pkt := make([]byte, 10+len(quicPayload))
		pkt[3] = atypIPv4
		copy(pkt[4:8], []byte{198, 51, 100, 20})
		binary.BigEndian.PutUint16(pkt[8:10], 9001)
		copy(pkt[10:], quicPayload)
		if _, err := uc.Write(pkt); err != nil {
			t.Fatalf("write QUIC datagram %d: %v", i, err)
		}
		rbuf := make([]byte, 2048)
		_ = uc.SetReadDeadline(time.Now().Add(3 * time.Second))
		rn, err := uc.Read(rbuf)
		if err != nil {
			t.Fatalf("read QUIC datagram %d: %v", i, err)
		}
		if rn != 10+len(quicPayload) || rbuf[3] != atypIPv4 || !bytes.Equal(rbuf[10:rn], quicPayload) {
			t.Fatalf("unexpected QUIC echo %d: len=%d atyp=%d", i, rn, rbuf[3])
		}
	}

	// 2. Domain-addressed UDP datagram returns IPv4-framed reply
	domain := "example.test"
	domPayload := []byte("domain-udp-quic")
	domPkt := make([]byte, 0, 7+len(domain)+len(domPayload))
	domPkt = append(domPkt, 0x00, 0x00, 0x00, atypDomain, byte(len(domain)))
	domPkt = append(domPkt, []byte(domain)...)
	domPkt = append(domPkt, byte(9001>>8), byte(9001&0xFF))
	domPkt = append(domPkt, domPayload...)
	if _, err := uc.Write(domPkt); err != nil {
		t.Fatalf("write domain UDP datagram: %v", err)
	}
	rbuf := make([]byte, 2048)
	_ = uc.SetReadDeadline(time.Now().Add(3 * time.Second))
	rn, err := uc.Read(rbuf)
	if err != nil {
		t.Fatalf("read domain UDP reply: %v", err)
	}
	if rbuf[3] != atypIPv4 || !bytes.Equal(rbuf[4:8], []byte{198, 51, 100, 20}) || string(rbuf[10:rn]) != string(domPayload) {
		t.Fatalf("unexpected domain UDP reply: len=%d atyp=%d src=%v payload=%q", rn, rbuf[3], rbuf[4:8], rbuf[10:rn])
	}
}
