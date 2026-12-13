package com.socksgate.vpn

import com.socksgate.data.AetherSettings
import com.socksgate.data.ConnectionMode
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

  @Test
  fun buildsGoolNat64CountryAndExitPolicyArgs() {
    val settings = AetherSettings(
      enabled = true,
      protocol = "gool",
      useHttp2 = true,
      nat64 = "GB",
      goolPeer = "162.159.192.1:2408",
      exitLoc = "!IR",
      masqueSni = "www.cloudflare.com,www.google.com",
    )
    val args = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = settings,
      upstreamSocksPort = 43210,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
    )

    assertTrue(args.contains("--gool"))
    assertTrue(args.contains("--h2"))
    assertTrue(args.contains("--nat64"))
    assertTrue(args.contains("GB"))
    assertTrue(args.contains("--gool-peer"))
    assertTrue(args.contains("162.159.192.1:2408"))
    assertTrue(args.contains("--exit-loc"))
    assertTrue(args.contains("!IR"))
    assertTrue(args.contains("--masque-sni"))
    assertTrue(args.contains("www.cloudflare.com,www.google.com"))
  }

  @Test
  fun buildsGoolNat64AutoAndOffArgs() {
    val autoArgs = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(enabled = true, protocol = "gool", nat64 = "auto"),
      upstreamSocksPort = null,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
    )
    org.junit.Assert.assertFalse(autoArgs.contains("--nat64"))

    val offArgs = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(enabled = true, protocol = "gool", nat64 = "off"),
      upstreamSocksPort = null,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
    )
    assertTrue(offArgs.contains("--nat64"))
    assertTrue(offArgs.contains("off"))
  }

  @Test
  fun buildsGoolClassicAndReverseFallback() {
    val classicArgs = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(enabled = true, protocol = "gool-classic", nat64 = "GB"),
      upstreamSocksPort = null,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
    )
    assertTrue(classicArgs.contains("--gool-classic"))
    org.junit.Assert.assertFalse(classicArgs.contains("--nat64"))

    val reverseArgs = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(enabled = true, protocol = "gool-classic", useHttp2 = false, psiphonMode = "reverse"),
      upstreamSocksPort = null,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
      psiphonBinaryPath = "/data/app/libpsiphon.so",
      internalBindPort = 1921,
    )
    assertTrue(reverseArgs.contains("--psiphon-reverse"))
    assertTrue(reverseArgs.contains("--masque"))
    assertTrue(reverseArgs.contains("--h2"))
  }

  @Test
  fun buildsHandshakeViaHttp3WithOpenerAndInsecure() {
    val args = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(
        enabled = true,
        protocol = "masque",
        useHttp2 = false,
        handshakeVia = "DE",
        opener = "stun",
        insecure = true,
      ),
      upstreamSocksPort = null,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
      psiphonBinaryPath = "/data/app/libpsiphon.so",
    )

    org.junit.Assert.assertFalse(args.contains("--h2"))
    assertTrue(args.contains("--h3"))
    assertTrue(args.contains("--handshake-via"))
    assertTrue(args.contains("DE"))
    assertTrue(args.contains("--psiphon-bin"))
    assertTrue(args.contains("/data/app/libpsiphon.so"))
    assertTrue(args.contains("--opener"))
    assertTrue(args.contains("stun"))
    assertTrue(args.contains("--insecure"))
  }

  @Test
  fun buildsChainedHttp3MasqueAndGoolArgsOverOpenVpn() {
    val masqueArgs = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(enabled = true, protocol = "masque", useHttp2 = false),
      upstreamSocksPort = 43210,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
    )
    assertTrue(masqueArgs.contains("--masque"))
    assertTrue(masqueArgs.contains("--h3"))
    org.junit.Assert.assertFalse(masqueArgs.contains("--h2"))
    assertTrue(masqueArgs.contains("--upstream"))
    assertTrue(masqueArgs.contains("socks5://127.0.0.1:43210"))

    val goolArgs = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(enabled = true, protocol = "gool", useHttp2 = false, nat64 = "GB"),
      upstreamSocksPort = 43210,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
    )
    assertTrue(goolArgs.contains("--gool"))
    assertTrue(goolArgs.contains("--h3"))
    org.junit.Assert.assertFalse(goolArgs.contains("--h2"))
    assertTrue(goolArgs.contains("--nat64"))
    assertTrue(goolArgs.contains("GB"))
  }

  @Test
  fun resolvesConnectionModeAndBuildsAetherAloneArgs() {
    assertEquals(ConnectionMode.OPENVPN_ONLY, ConnectionMode.fromId(null, legacyAetherEnabled = false))
    assertEquals(ConnectionMode.AETHER_OVER_OPENVPN, ConnectionMode.fromId(null, legacyAetherEnabled = true))
    assertEquals(ConnectionMode.AETHER_ALONE, ConnectionMode.fromId("aether_alone", legacyAetherEnabled = false))

    val standaloneArgs = AetherProcessManager.buildArgs(
      binaryPath = "/data/app/libaether.so",
      aetherDir = File("/tmp/aether"),
      settings = AetherSettings(
        enabled = true,
        connectionMode = ConnectionMode.AETHER_ALONE,
        protocol = "masque",
        useHttp2 = false,
      ),
      upstreamSocksPort = null,
      bindAddress = "127.0.0.1",
      bindPort = 10810,
    )
    assertTrue(standaloneArgs.contains("--masque"))
    assertTrue(standaloneArgs.contains("--h3"))
    assertTrue(standaloneArgs.contains("--bind"))
    assertTrue(standaloneArgs.contains("127.0.0.1:10810"))
    org.junit.Assert.assertFalse(standaloneArgs.contains("--upstream"))
  }
}
