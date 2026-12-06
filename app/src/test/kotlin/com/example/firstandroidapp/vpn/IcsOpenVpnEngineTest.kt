package com.example.firstandroidapp.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IcsOpenVpnEngineTest {
  @Test
  fun sanitizesOvpnConfigForManagedExecution() {
    val raw = """
      client
      dev tun
      proto tcp-client
      remote vpn.example.com 1194
      auth-user-pass creds.txt
      management 127.0.0.1 7505
      management-query-proxy
      daemon
      <ca>
      -----BEGIN CERTIFICATE-----
      MIIFake==
      -----END CERTIFICATE-----
      </ca>
    """.trimIndent()

    val sanitized = IcsOpenVpnEngine.sanitizeConfig(raw, "/data/user/0/app/cache/ovpn_mgmtsocket")

    assertFalse(sanitized.contains("auth-user-pass creds.txt"))
    assertFalse(sanitized.contains("management 127.0.0.1 7505"))
    assertFalse(sanitized.contains("management-query-proxy"))
    assertFalse(sanitized.lines().any { it.trim() == "daemon" })

    assertTrue(sanitized.lines().any { it.trim() == "auth-user-pass" })
    assertTrue(sanitized.contains("management /data/user/0/app/cache/ovpn_mgmtsocket unix"))
    assertTrue(sanitized.contains("management-client"))
    assertTrue(sanitized.contains("management-query-passwords"))
    assertTrue(sanitized.contains("management-hold"))
    assertTrue(sanitized.contains("ifconfig-noexec"))
    assertTrue(sanitized.contains("route-noexec"))
    assertTrue(sanitized.contains("-----BEGIN CERTIFICATE-----"))
  }
}
