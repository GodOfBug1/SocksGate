package main

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math/rand"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

const nicID = tcpip.NICID(1)

type cachedDNS struct {
	ip        netip.Addr
	expiresAt time.Time
}

type NetStack struct {
	stack      *stack.Stack
	ep         *channel.Endpoint
	localAddr  tcpip.Address
	dnsServers []tcpip.Address

	dnsMu    sync.RWMutex
	dnsCache map[string]cachedDNS
}

func NewNetStack(localIP string, mtu int, dnsList []string) (*NetStack, error) {
	parsedIP, err := netip.ParseAddr(strings.TrimSpace(localIP))
	if err != nil || !parsedIP.Is4() {
		return nil, fmt.Errorf("invalid IPv4 tunnel address %q", localIP)
	}
	if mtu < 576 {
		mtu = 576
	} else if mtu > 1500 {
		mtu = 1500
	}

	var dnsAddrs []tcpip.Address
	for _, raw := range dnsList {
		trimmed := strings.TrimSpace(raw)
		if trimmed == "" {
			continue
		}
		if addr, err := netip.ParseAddr(trimmed); err == nil && addr.Is4() {
			dnsAddrs = append(dnsAddrs, tcpip.AddrFrom4(addr.As4()))
		}
	}
	if len(dnsAddrs) == 0 {
		dnsAddrs = []tcpip.Address{
			tcpip.AddrFrom4([4]byte{1, 1, 1, 1}),
			tcpip.AddrFrom4([4]byte{8, 8, 8, 8}),
		}
	}

	s := stack.New(stack.Options{
		NetworkProtocols: []stack.NetworkProtocolFactory{
			ipv4.NewProtocol,
			ipv6.NewProtocol,
		},
		TransportProtocols: []stack.TransportProtocolFactory{
			tcp.NewProtocol,
			udp.NewProtocol,
			icmp.NewProtocol4,
			icmp.NewProtocol6,
		},
	})

	sackOpt := tcpip.TCPSACKEnabled(true)
	if err := s.SetTransportProtocolOption(tcp.ProtocolNumber, &sackOpt); err != nil {
		return nil, fmt.Errorf("enable TCP SACK: %v", err)
	}
	modRecv := tcpip.TCPModerateReceiveBufferOption(true)
	_ = s.SetTransportProtocolOption(tcp.ProtocolNumber, &modRecv)

	sndRange := tcpip.TCPSendBufferSizeRangeOption{Min: 4 << 10, Default: 256 << 10, Max: 4 << 20}
	_ = s.SetTransportProtocolOption(tcp.ProtocolNumber, &sndRange)
	rcvRange := tcpip.TCPReceiveBufferSizeRangeOption{Min: 4 << 10, Default: 256 << 10, Max: 4 << 20}
	_ = s.SetTransportProtocolOption(tcp.ProtocolNumber, &rcvRange)

	ep := channel.New(2048, uint32(mtu), "")
	if err := s.CreateNIC(nicID, ep); err != nil {
		ep.Close()
		s.Close()
		return nil, fmt.Errorf("CreateNIC: %v", err)
	}

	localAddr := tcpip.AddrFrom4(parsedIP.As4())
	protoAddr := tcpip.ProtocolAddress{
		Protocol: ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddressWithPrefix{
			Address:   localAddr,
			PrefixLen: 32,
		},
	}
	if err := s.AddProtocolAddress(nicID, protoAddr, stack.AddressProperties{}); err != nil {
		ep.Close()
		s.Close()
		return nil, fmt.Errorf("AddProtocolAddress: %v", err)
	}

	// Default route via tunnel NIC
	s.SetRouteTable([]tcpip.Route{
		{
			Destination: header.IPv4EmptySubnet,
			NIC:         nicID,
		},
	})

	return &NetStack{
		stack:      s,
		ep:         ep,
		localAddr:  localAddr,
		dnsServers: dnsAddrs,
		dnsCache:   make(map[string]cachedDNS),
	}, nil
}

func (n *NetStack) Close() {
	n.ep.Close()
	n.stack.Close()
}

func (n *NetStack) InjectInbound(raw []byte) {
	if len(raw) < 20 {
		return
	}
	version := raw[0] >> 4
	var protoNum tcpip.NetworkProtocolNumber
	switch version {
	case 4:
		protoNum = ipv4.ProtocolNumber
	case 6:
		protoNum = ipv6.ProtocolNumber
	default:
		return
	}
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(raw),
	})
	defer pkt.DecRef()
	n.ep.InjectInbound(protoNum, pkt)
}

func (n *NetStack) ReadOutbound(ctx context.Context) ([]byte, bool) {
	pkt := n.ep.ReadContext(ctx)
	if pkt == nil {
		return nil, false
	}
	view := pkt.ToView()
	out := make([]byte, view.Size())
	copy(out, view.AsSlice())
	view.Release()
	pkt.DecRef()
	return out, true
}

func (n *NetStack) ResolveHost(ctx context.Context, host string) (netip.Addr, error) {
	trimmed := strings.TrimSpace(host)
	if addr, err := netip.ParseAddr(trimmed); err == nil {
		if addr.Is4In6() {
			return addr.Unmap(), nil
		}
		if addr.Is4() {
			return addr, nil
		}
		return netip.Addr{}, fmt.Errorf("IPv6 target not supported on IPv4 OpenVPN tunnel: %s", host)
	}

	key := strings.ToLower(strings.TrimSuffix(trimmed, "."))
	n.dnsMu.RLock()
	if entry, ok := n.dnsCache[key]; ok && time.Now().Before(entry.expiresAt) {
		n.dnsMu.RUnlock()
		return entry.ip, nil
	}
	n.dnsMu.RUnlock()

	var lastErr error
	for _, dnsServer := range n.dnsServers {
		for attempt := 0; attempt < 2; attempt++ {
			if ctx.Err() != nil {
				return netip.Addr{}, ctx.Err()
			}
			addr, err := n.queryDNS(ctx, dnsServer, key)
			if err == nil {
				n.dnsMu.Lock()
				n.dnsCache[key] = cachedDNS{ip: addr, expiresAt: time.Now().Add(60 * time.Second)}
				n.dnsMu.Unlock()
				return addr, nil
			}
			lastErr = err
		}
	}
	if lastErr == nil {
		lastErr = errors.New("timeout")
	}
	return netip.Addr{}, fmt.Errorf("DNS resolution failed for %s: %w", host, lastErr)
}

func (n *NetStack) queryDNS(ctx context.Context, dnsServer tcpip.Address, domain string) (netip.Addr, error) {
	txID := uint16(rand.Intn(0xFFFF) + 1)
	query, err := buildDNSQuery(txID, domain)
	if err != nil {
		return netip.Addr{}, err
	}

	laddr := tcpip.FullAddress{NIC: nicID, Addr: n.localAddr}
	raddr := tcpip.FullAddress{NIC: nicID, Addr: dnsServer, Port: 53}
	conn, err := gonet.DialUDP(n.stack, &laddr, &raddr, ipv4.ProtocolNumber)
	if err != nil {
		return netip.Addr{}, err
	}
	defer conn.Close()

	deadline := time.Now().Add(2 * time.Second)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}
	_ = conn.SetDeadline(deadline)

	if _, err := conn.Write(query); err != nil {
		return netip.Addr{}, err
	}

	buf := make([]byte, 1500)
	nr, err := conn.Read(buf)
	if err != nil {
		return netip.Addr{}, err
	}
	return parseDNSAResponse(buf[:nr], txID)
}

func (n *NetStack) DialTCP(ctx context.Context, host string, port uint16) (net.Conn, error) {
	ipAddr, err := n.ResolveHost(ctx, host)
	if err != nil {
		return nil, err
	}
	raddr := tcpip.FullAddress{
		NIC:  nicID,
		Addr: tcpip.AddrFrom4(ipAddr.As4()),
		Port: port,
	}
	return gonet.DialContextTCP(ctx, n.stack, raddr, ipv4.ProtocolNumber)
}

func (n *NetStack) DialUDPResolved(ctx context.Context, host string, port uint16) (net.Conn, netip.Addr, error) {
	ipAddr, err := n.ResolveHost(ctx, host)
	if err != nil {
		return nil, netip.Addr{}, err
	}
	laddr := tcpip.FullAddress{NIC: nicID, Addr: n.localAddr}
	raddr := tcpip.FullAddress{
		NIC:  nicID,
		Addr: tcpip.AddrFrom4(ipAddr.As4()),
		Port: port,
	}
	conn, err := gonet.DialUDP(n.stack, &laddr, &raddr, ipv4.ProtocolNumber)
	if err != nil {
		return nil, netip.Addr{}, err
	}
	return conn, ipAddr, nil
}

func (n *NetStack) DialUDP(ctx context.Context, host string, port uint16) (net.Conn, error) {
	conn, _, err := n.DialUDPResolved(ctx, host, port)
	return conn, err
}

func buildDNSQuery(txID uint16, domain string) ([]byte, error) {
	labels := strings.Split(strings.Trim(domain, "."), ".")
	if len(labels) == 0 {
		return nil, fmt.Errorf("empty domain")
	}
	buf := make([]byte, 12, 64)
	binary.BigEndian.PutUint16(buf[0:2], txID)
	binary.BigEndian.PutUint16(buf[2:4], 0x0100) // RD=1
	binary.BigEndian.PutUint16(buf[4:6], 1)      // QDCOUNT=1
	for _, label := range labels {
		if len(label) == 0 || len(label) > 63 {
			return nil, fmt.Errorf("invalid DNS label %q", label)
		}
		buf = append(buf, byte(len(label)))
		buf = append(buf, []byte(label)...)
	}
	buf = append(buf, 0)         // root terminator
	buf = append(buf, 0, 1)      // QTYPE = A
	buf = append(buf, 0, 1)      // QCLASS = IN
	return buf, nil
}

func parseDNSAResponse(resp []byte, expectedTxID uint16) (netip.Addr, error) {
	if len(resp) < 12 {
		return netip.Addr{}, io.ErrUnexpectedEOF
	}
	if binary.BigEndian.Uint16(resp[0:2]) != expectedTxID {
		return netip.Addr{}, errors.New("DNS txid mismatch")
	}
	flags := binary.BigEndian.Uint16(resp[2:4])
	rcode := flags & 0x000F
	if rcode != 0 {
		return netip.Addr{}, fmt.Errorf("DNS error rcode=%d", rcode)
	}
	qdCount := int(binary.BigEndian.Uint16(resp[4:6]))
	anCount := int(binary.BigEndian.Uint16(resp[6:8]))
	pos := 12

	for i := 0; i < qdCount; i++ {
		next, err := skipDNSName(resp, pos)
		if err != nil {
			return netip.Addr{}, err
		}
		if next+4 > len(resp) {
			return netip.Addr{}, io.ErrUnexpectedEOF
		}
		pos = next + 4
	}

	for i := 0; i < anCount; i++ {
		next, err := skipDNSName(resp, pos)
		if err != nil {
			return netip.Addr{}, err
		}
		if next+10 > len(resp) {
			return netip.Addr{}, io.ErrUnexpectedEOF
		}
		rtype := binary.BigEndian.Uint16(resp[next : next+2])
		rclass := binary.BigEndian.Uint16(resp[next+2 : next+4])
		rdlen := int(binary.BigEndian.Uint16(resp[next+8 : next+10]))
		rdataStart := next + 10
		if rdataStart+rdlen > len(resp) {
			return netip.Addr{}, io.ErrUnexpectedEOF
		}
		if rtype == 1 && rclass == 1 && rdlen == 4 {
			var b [4]byte
			copy(b[:], resp[rdataStart:rdataStart+4])
			return netip.AddrFrom4(b), nil
		}
		pos = rdataStart + rdlen
	}
	return netip.Addr{}, errors.New("no A record found")
}

func skipDNSName(buf []byte, pos int) (int, error) {
	for pos < len(buf) {
		l := int(buf[pos])
		if l == 0 {
			return pos + 1, nil
		}
		if (l & 0xC0) == 0xC0 {
			if pos+2 > len(buf) {
				return 0, io.ErrUnexpectedEOF
			}
			return pos + 2, nil
		}
		if (l & 0xC0) != 0 {
			return 0, errors.New("invalid DNS label encoding")
		}
		pos += 1 + l
		if pos > len(buf) {
			return 0, io.ErrUnexpectedEOF
		}
	}
	return 0, io.ErrUnexpectedEOF
}
