//go:build unix || linux || android

package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"syscall"
)

func receiveTunFd(ctlSockPath string, onListening func()) (int, error) {
	_ = os.Remove(ctlSockPath)
	addr := &net.UnixAddr{Name: ctlSockPath, Net: "unix"}
	ln, err := net.ListenUnix("unix", addr)
	if err != nil {
		return -1, fmt.Errorf("listen control unix socket %s: %w", ctlSockPath, err)
	}
	defer func() {
		_ = ln.Close()
		_ = os.Remove(ctlSockPath)
	}()

	if onListening != nil {
		onListening()
	}

	conn, err := ln.AcceptUnix()
	if err != nil {
		return -1, fmt.Errorf("accept control connection: %w", err)
	}
	defer conn.Close()

	buf := make([]byte, 16)
	oob := make([]byte, syscall.CmsgSpace(4*4))
	_, oobn, _, _, err := conn.ReadMsgUnix(buf, oob)
	if err != nil {
		return -1, fmt.Errorf("ReadMsgUnix: %w", err)
	}

	cmsgs, err := syscall.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		return -1, fmt.Errorf("ParseSocketControlMessage: %w", err)
	}
	for _, m := range cmsgs {
		fds, err := syscall.ParseUnixRights(&m)
		if err == nil && len(fds) > 0 {
			return fds[0], nil
		}
	}
	return -1, fmt.Errorf("no TUN file descriptor received via SCM_RIGHTS")
}

func pumpTunFd(ctx context.Context, tunFd int, ns *NetStack, onFatal func(error)) {
	_ = syscall.SetsockoptInt(tunFd, syscall.SOL_SOCKET, syscall.SO_RCVBUF, 2*1024*1024)
	_ = syscall.SetsockoptInt(tunFd, syscall.SOL_SOCKET, syscall.SO_SNDBUF, 2*1024*1024)

	var firstRx atomic.Bool
	var firstTx atomic.Bool
	var wg sync.WaitGroup

	// Inbound: OpenVPN socketpair -> gVisor NetStack
	wg.Add(1)
	go func() {
		defer wg.Done()
		buf := make([]byte, 32*1024)
		for {
			if ctx.Err() != nil {
				return
			}
			n, err := syscall.Read(tunFd, buf)
			if err != nil {
				if err == syscall.EINTR {
					continue
				}
				if ctx.Err() == nil {
					onFatal(fmt.Errorf("TUN read error: %w", err))
				}
				return
			}
			if n <= 0 {
				if ctx.Err() == nil {
					onFatal(fmt.Errorf("TUN socketpair closed (EOF)"))
				}
				return
			}
			pkt := buf[:n]
			if firstRx.CompareAndSwap(false, true) {
				log.Printf("DEBUG First gVisor TUN RX (%s)", formatIPSummary(pkt))
			}
			ns.InjectInbound(pkt)
		}
	}()

	// Outbound: gVisor NetStack -> OpenVPN socketpair
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			pkt, ok := ns.ReadOutbound(ctx)
			if !ok {
				return
			}
			if firstTx.CompareAndSwap(false, true) {
				log.Printf("DEBUG First gVisor TUN TX (%s)", formatIPSummary(pkt))
			}
			if _, err := syscall.Write(tunFd, pkt); err != nil {
				if ctx.Err() == nil {
					onFatal(fmt.Errorf("TUN write error: %w", err))
				}
				return
			}
		}
	}()

	go func() {
		<-ctx.Done()
		_ = syscall.Shutdown(tunFd, syscall.SHUT_RDWR)
		_ = syscall.Close(tunFd)
	}()

	wg.Wait()
}
