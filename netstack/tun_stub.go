//go:build !unix && !linux && !android

package main

import (
	"context"
	"fmt"
)

func receiveTunFd(ctlSockPath string, onListening func()) (int, error) {
	return -1, fmt.Errorf("Unix SCM_RIGHTS FD passing is only supported on Unix/Android targets")
}

func pumpTunFd(ctx context.Context, tunFd int, ns *NetStack, onFatal func(error)) {
	onFatal(fmt.Errorf("pumpTunFd is only supported on Unix/Android targets"))
}
