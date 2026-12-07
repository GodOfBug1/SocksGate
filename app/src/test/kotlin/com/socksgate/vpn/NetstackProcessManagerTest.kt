package com.socksgate.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetstackProcessManagerTest {
  @Test
  fun buildsExpectedNetstackArgs() {
    val cfg = TunnelConfig(
      localIp = "172.18.13.188",
      prefixLength = 24,
      dnsServers = listOf("172.16.0.4", "1.1.1.1"),
      mtu = 1400,
    )
    val args = NetstackProcessManager.buildArgs(
      binaryPath = "/data/app/libnetstack.so",
      ctlSockPath = "/data/user/0/com.socksgate/cache/netstack_ctl.sock",
      listenAddress = "127.0.0.1",
      listenPort = 10810,
      tunnelConfig = cfg,
    )

    assertEquals("/data/app/libnetstack.so", args[0])
    assertTrue(args.contains("--ctl-sock"))
    assertTrue(args.contains("/data/user/0/com.socksgate/cache/netstack_ctl.sock"))
    assertTrue(args.contains("--listen"))
    assertTrue(args.contains("127.0.0.1:10810"))
    assertTrue(args.contains("--ip"))
    assertTrue(args.contains("172.18.13.188"))
    assertTrue(args.contains("--mtu"))
    assertTrue(args.contains("1400"))
    assertTrue(args.contains("--dns"))
    assertTrue(args.contains("172.16.0.4,1.1.1.1"))
  }
}
