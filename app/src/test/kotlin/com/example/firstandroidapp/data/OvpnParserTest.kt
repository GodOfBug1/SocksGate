package com.example.firstandroidapp.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OvpnParserTest {
  @Test
  fun parsesCompleteOvpnConfig() {
    val sample = """
      client
      dev tun
      proto tcp-client
      remote vpn.example.com 443
      cipher AES-256-CBC
      data-ciphers AES-256-GCM:AES-128-GCM
      auth SHA512
      auth-user-pass
      key-direction 1
      <ca>
      -----BEGIN CERTIFICATE-----
      MIIFakeCA==
      -----END CERTIFICATE-----
      </ca>
      <tls-auth>
      # comment
      0123456789abcdef
      </tls-auth>
    """.trimIndent()

    val result = OvpnParser.parse(sample)
    assertTrue(result.isSuccess)
    val parsed = result.getOrThrow()
    assertEquals("vpn.example.com", parsed.remoteHost)
    assertEquals(443, parsed.remotePort)
    assertEquals("tcp", parsed.protocol)
    assertEquals("AES-256-GCM", parsed.cipher)
    assertEquals("SHA512", parsed.authDigest)
    assertEquals(1, parsed.keyDirection)
    assertTrue(parsed.requiresAuth)
    assertNotNull(parsed.caPem)
    assertNotNull(parsed.tlsAuthKey)
  }

  @Test
  fun failsWhenRemoteDirectiveIsMissing() {
    val badConfig = """
      client
      dev tun
      proto udp
    """.trimIndent()

    val result = OvpnParser.parse(badConfig)
    assertTrue(result.isFailure)
  }
}
