package com.socksgate.vpn

import com.socksgate.data.AetherSettings
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AetherProcessManagerTest {
  @Test
  fun defaultAetherSettingsUseTurboAndCloudflareSni() {
    val defaults = AetherSettings()
    assertEquals("turbo", defaults.scanMode)
    assertEquals("www.cloudflare.com", defaults.masqueSni)
  }

  @Test
  fun buildsExpectedChainedMasqueArgs() {
    val settings = AetherSettings(
      enabled = true,
      protocol = "masque",
      useHttp2 = true,
      scanMode = "turbo",
      noizeProfile = "aggressive",
      peerEndpoint = "162.159.196.1:443",
      masqueSni = "consumer-masque.cloudflareclient.com",
      fragment = true,
      quickReconnect = true,
    )
    val args = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = settings,
      upstreamSocksPort = 43210,
      bindAddress = "127.0.0.1",
      bindPort = 10809,
    )

    assertTrue(args.contains("--masque"))
    assertTrue(args.contains("--h2"))
    assertTrue(args.contains("--upstream"))
    assertTrue(args.contains("socks5://127.0.0.1:43210"))
    assertTrue(args.contains("--bind"))
    assertTrue(args.contains("127.0.0.1:10809"))
    assertTrue(args.contains("--scan"))
    assertTrue(args.contains("turbo"))
    assertTrue(args.contains("--noize"))
    assertTrue(args.contains("aggressive"))
    assertTrue(args.contains("--peer"))
    assertTrue(args.contains("162.159.196.1:443"))
    assertTrue(args.contains("--masque-sni"))
    assertTrue(args.contains("consumer-masque.cloudflareclient.com"))
    assertTrue(args.contains("--fragment"))
    assertTrue(args.contains("--quick-reconnect"))
  }

  @Test
  fun buildsPsiphonChainArgs() {
    val settings = AetherSettings(
      enabled = true,
      protocol = "masque",
      psiphonMode = "chain",
      psiphonShape = "cdn",
      psiphonRegion = "de",
      psiphonHttpBind = "127.0.0.1:8118",
      psiphonCdnIps = "1.2.3.4",
      psiphonCdnSni = "cdn.example.com",
      psiphonCdnSets = "cloudflare,fastly",
    )
    val args = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = settings,
      upstreamSocksPort = 43210,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
      psiphonBinaryPath = "/data/app/libpsiphon.so",
      psiphonConfigPath = "/tmp/aether/psiphon-custom.json",
      internalBindPort = 1919,
    )

    assertTrue(args.contains("--psiphon"))
    assertTrue(args.contains("--psiphon-bin"))
    assertTrue(args.contains("/data/app/libpsiphon.so"))
    assertTrue(args.contains("--psiphon-bind"))
    assertTrue(args.contains("127.0.0.1:10810"))
    assertTrue(args.contains("--bind"))
    assertTrue(args.contains("127.0.0.1:1919"))
    assertTrue(args.contains("--psiphon-mode"))
    assertTrue(args.contains("cdn"))
    assertTrue(args.contains("--psiphon-region"))
    assertTrue(args.contains("DE"))
    assertTrue(args.contains("--psiphon-http"))
    assertTrue(args.contains("127.0.0.1:8118"))
    assertTrue(args.contains("--psiphon-config"))
    assertTrue(args.contains("/tmp/aether/psiphon-custom.json"))
    assertTrue(args.contains("--psiphon-cdn-ips"))
    assertTrue(args.contains("1.2.3.4"))
    assertTrue(args.contains("--psiphon-cdn-sni"))
    assertTrue(args.contains("cdn.example.com"))
    assertTrue(args.contains("--psiphon-cdn-sets"))
    assertTrue(args.contains("cloudflare,fastly"))
  }

  @Test
  fun buildsPsiphonReverseArgs() {
    val settings = AetherSettings(
      enabled = true,
      protocol = "wg",
      useHttp2 = false,
      psiphonMode = "reverse",
      psiphonShape = "direct",
    )
    val args = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = settings,
      upstreamSocksPort = null,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
      psiphonBinaryPath = "/data/app/libpsiphon.so",
      internalBindPort = 1921,
    )

    assertTrue(args.contains("--psiphon-reverse"))
    assertTrue(args.contains("--masque"))
    assertTrue(args.contains("--h2"))
    assertTrue(args.contains("--bind"))
    assertTrue(args.contains("127.0.0.1:10810"))
    assertTrue(args.contains("--psiphon-bind"))
    assertTrue(args.contains("127.0.0.1:1921"))
    assertTrue(args.contains("--psiphon-mode"))
    assertTrue(args.contains("direct"))
  }

  @Test
  fun buildsPsiphonOnlyArgs() {
    val settings = AetherSettings(
      enabled = true,
      protocol = "masque",
      psiphonMode = "only",
      psiphonRegion = "NL",
    )
    val args = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = settings,
      upstreamSocksPort = 43210,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
      psiphonBinaryPath = "/data/app/libpsiphon.so",
    )

    assertTrue(args.contains("--psiphon-only"))
    assertTrue(args.contains("--bind"))
    assertTrue(args.contains("127.0.0.1:10810"))
    assertTrue(args.contains("--upstream"))
    assertTrue(args.contains("socks5://127.0.0.1:43210"))
    assertTrue(args.contains("--psiphon-region"))
    assertTrue(args.contains("NL"))
    org.junit.Assert.assertFalse(args.contains("--masque"))
    org.junit.Assert.assertFalse(args.contains("--scan"))
  }
}
