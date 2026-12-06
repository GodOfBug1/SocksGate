package com.example.firstandroidapp.data

import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

data class WarpKeyPair(
  val publicKeyBase64: String,
  val privateKeyPem: String,
)

object WarpKeyGenerator {
  fun generateMasqueKeyPair(): WarpKeyPair {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(ECGenParameterSpec("secp256r1"))
    val pair = kpg.generateKeyPair()

    val pubBase64 = Base64.getEncoder().encodeToString(pair.public.encoded)
    val privBase64 = Base64.getMimeEncoder(64, "\n".toByteArray())
      .encodeToString(pair.private.encoded)
    val privPem = "-----BEGIN PRIVATE KEY-----\n$privBase64\n-----END PRIVATE KEY-----"
    return WarpKeyPair(
      publicKeyBase64 = pubBase64,
      privateKeyPem = privPem,
    )
  }
}
