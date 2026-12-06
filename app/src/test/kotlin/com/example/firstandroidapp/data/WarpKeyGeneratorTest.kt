package com.example.firstandroidapp.data

import java.util.Base64
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpKeyGeneratorTest {
  @Test
  fun generatesValidEcP256MasqueKeyPair() {
    val pair = WarpKeyGenerator.generateMasqueKeyPair()
    val pubBytes = Base64.getDecoder().decode(pair.publicKeyBase64)
    assertTrue(pubBytes.isNotEmpty())
    assertTrue(pair.privateKeyPem.startsWith("-----BEGIN PRIVATE KEY-----"))
    assertTrue(pair.privateKeyPem.endsWith("-----END PRIVATE KEY-----"))
  }
}
