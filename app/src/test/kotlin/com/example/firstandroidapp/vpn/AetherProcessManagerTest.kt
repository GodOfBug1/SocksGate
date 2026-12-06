package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.AetherSettings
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
}
