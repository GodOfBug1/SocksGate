package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

func main() {
	log.SetFlags(0)
	log.SetOutput(os.Stdout)

	ctlSock := flag.String("ctl-sock", "", "Unix domain socket path to receive TUN fd via SCM_RIGHTS")
	listenAddr := flag.String("listen", "127.0.0.1:10810", "SOCKS5 listen address host:port")
	tunnelIP := flag.String("ip", "10.8.0.2", "Local IPv4 address assigned by OpenVPN")
	mtu := flag.Int("mtu", 1400, "Tunnel MTU")
	dnsArg := flag.String("dns", "1.1.1.1,8.8.8.8", "Comma-separated IPv4 DNS servers")
	userArg := flag.String("user", "", "Optional SOCKS5 username (overrides SOCKSGATE_USER)")
	passArg := flag.String("pass", "", "Optional SOCKS5 password (overrides SOCKSGATE_PASS)")
	flag.Parse()

	if *ctlSock == "" {
		log.Fatalf("ERROR --ctl-sock is required")
	}

	username := *userArg
	if username == "" {
		username = os.Getenv("SOCKSGATE_USER")
	}
	password := *passArg
	if password == "" {
		password = os.Getenv("SOCKSGATE_PASS")
	}

	dnsList := strings.Split(*dnsArg, ",")
	ns, err := NewNetStack(*tunnelIP, *mtu, dnsList)
	if err != nil {
		log.Fatalf("ERROR Failed to initialize gVisor netstack: %v", err)
	}
	defer ns.Close()

	tunFd, err := receiveTunFd(*ctlSock, func() {
		fmt.Printf("CTL_READY %s\n", *ctlSock)
		_ = os.Stdout.Sync()
	})
	if err != nil {
		log.Fatalf("ERROR Failed to receive TUN fd: %v", err)
	}

	srv, err := StartSocks5Server(*listenAddr, ns, username, password)
	if err != nil {
		log.Fatalf("ERROR Failed to listen SOCKS5 on %s: %v", *listenAddr, err)
	}
	defer srv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-sigCh
		cancel()
	}()

	errCh := make(chan error, 1)
	go pumpTunFd(ctx, tunFd, ns, func(pumpErr error) {
		select {
		case errCh <- pumpErr:
		default:
		}
		cancel()
	})

	fmt.Printf("READY %s\n", srv.Addr().String())
	_ = os.Stdout.Sync()

	ticker := time.NewTicker(1 * time.Second)
	defer ticker.Stop()
	var prevIn, prevOut, prevActive int64

	for {
		select {
		case <-ctx.Done():
			select {
			case perr := <-errCh:
				log.Printf("WARN %v", perr)
			default:
			}
			return
		case <-ticker.C:
			active, totalIn, totalOut := srv.Stats()
			dIn := totalIn - prevIn
			dOut := totalOut - prevOut
			if dIn > 0 || dOut > 0 || active != prevActive {
				fmt.Printf("STATS %d %d %d\n", active, dIn, dOut)
				_ = os.Stdout.Sync()
				prevIn = totalIn
				prevOut = totalOut
				prevActive = active
			}
		}
	}
}

func formatIPSummary(pkt []byte) string {
	if len(pkt) < 20 {
		return "short"
	}
	ver := pkt[0] >> 4
	if ver != 4 {
		return fmt.Sprintf("v%d len=%d", ver, len(pkt))
	}
	proto := pkt[9]
	return fmt.Sprintf("%dB v4 proto=%d %d.%d.%d.%d->%d.%d.%d.%d",
		len(pkt), proto,
		pkt[12], pkt[13], pkt[14], pkt[15],
		pkt[16], pkt[17], pkt[18], pkt[19],
	)
}
