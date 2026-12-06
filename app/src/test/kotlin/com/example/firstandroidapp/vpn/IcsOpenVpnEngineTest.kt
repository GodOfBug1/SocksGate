package com.example.firstandroidapp.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
      cipher AES-256-CBC
      mute 10
      auth-user-pass creds.txt
      management 127.0.0.1 7505
      management-query-proxy
      ifconfig-noexec
      route-noexec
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
    assertFalse(sanitized.contains("machine-readable-output"))
    assertFalse(sanitized.lines().any { it.trim() == "daemon" })
    assertFalse(sanitized.lines().any { it.trim() == "mute 10" })

    assertTrue(sanitized.lines().any { it.trim() == "auth-user-pass" })
    assertTrue(sanitized.contains("management /data/user/0/app/cache/ovpn_mgmtsocket unix"))
    assertTrue(sanitized.contains("management-client"))
    assertTrue(sanitized.contains("management-query-passwords"))
    assertTrue(sanitized.contains("management-hold"))
    assertFalse(sanitized.contains("ifconfig-noexec"))
    assertFalse(sanitized.contains("route-noexec"))
    assertTrue(sanitized.contains("mute 0"))
    assertTrue(sanitized.contains("data-ciphers AES-256-GCM:AES-128-GCM:CHACHA20-POLY1305:AES-256-CBC:AES-128-CBC"))
    assertTrue(sanitized.contains("data-ciphers-fallback AES-256-CBC"))
    assertTrue(sanitized.contains("tls-cert-profile insecure"))
    assertTrue(sanitized.contains("-----BEGIN CERTIFICATE-----"))
  }

  @Test
  fun parsesPushReplyIpAndDns() {
    val line = "PUSH: Received control message: 'PUSH_REPLY,dhcp-option DNS 172.16.0.4,ping 20,ping-restart 60,topology subnet,route-gateway 172.18.8.1,ifconfig 172.18.11.188 255.255.248.0,peer-id 127'"
    val parsed = IcsOpenVpnEngine.parsePushReply(line)
    assertNotNull(parsed)
    assertEquals("172.18.11.188", parsed?.localIp)
    assertEquals(listOf("172.16.0.4"), parsed?.dnsServers)
  }
}
