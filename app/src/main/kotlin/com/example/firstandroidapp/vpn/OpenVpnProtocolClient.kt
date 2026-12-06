package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.LogStore
import com.example.firstandroidapp.data.ParsedOvpnConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

data class TunnelConfig(
  val localIp: String,
  val prefixLength: Int = 24,
  val dnsServers: List<String> = emptyList(),
  val gateway: String? = null,
  val mtu: Int = 1500,
)

class OpenVpnProtocolClient(
  private val config: ParsedOvpnConfig,
  private val username: String,
  private val password: String,
  private val onTunnelReady: (TunnelConfig, sendIpPacket: (ByteArray) -> Unit) -> ((ByteArray) -> Unit),
  private val onDisconnected: (String?) -> Unit,
) {
  private val running = AtomicBoolean(false)
  private val secureRandom = SecureRandom()

  private var udpSocket: DatagramSocket? = null
  private var tcpSocket: Socket? = null

  private val localSessionId = ByteArray(8).also { secureRandom.nextBytes(it) }
  private var remoteSessionId: ByteArray? = null

  private val controlSendPacketId = AtomicInteger(1)
  private val replayPacketId = AtomicInteger(1)
  private val dataSendPacketId = AtomicInteger(1)
  private var expectedControlRecvId = 1

  private val pendingAcks = ArrayList<Int>()
  private val reassemblyBuffer = ConcurrentHashMap<Int, ByteArray>()

  private var tlsAuthMode: TlsWrapMode = TlsWrapMode.NONE
  private var tlsKeyBytes: ByteArray? = null

  private var peerId: Int? = null
  private var negotiatedCipher: String = config.cipher
  private var negotiatedAuth: String = config.authDigest
  private var negotiatedMtu: Int = 1500
  private var keyExpansion: ByteArray? = null

  private var sslEngine: SSLEngine? = null
  private var appInBuffer = ByteBuffer.allocate(32 * 1024)
  private var netInBuffer = ByteBuffer.allocate(32 * 1024)
  private val tlsDecryptedStream = ByteArrayOutputStream()

  private val threads = mutableListOf<Thread>()

  fun start() {
    if (!running.compareAndSet(false, true)) return
    val worker = Thread(::runProtocol, "OpenVPN-Client").apply { isDaemon = true }
    threads.add(worker)
    worker.start()
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    runCatching { udpSocket?.close() }
    runCatching { tcpSocket?.close() }
    threads.forEach { runCatching { it.interrupt() } }
    threads.clear()
  }

  private fun runProtocol() {
    var disconnectError: String? = null
    try {
      LogStore.i(TAG, "Resolving ${config.remoteHost}:${config.remotePort} (${config.protocol.uppercase()})")
      val remoteAddr = InetAddress.getByName(config.remoteHost)
      initTlsWrapping()

      if (config.protocol == "tcp") {
        val sock = Socket()
        tcpSocket = sock
        sock.connect(InetSocketAddress(remoteAddr, config.remotePort), 15_000)
        sock.soTimeout = 10_000
        LogStore.i(TAG, "TCP connected to ${remoteAddr.hostAddress}:${config.remotePort}")
      } else {
        val sock = DatagramSocket()
        udpSocket = sock
        sock.connect(InetSocketAddress(remoteAddr, config.remotePort))
        sock.soTimeout = 5_000
        LogStore.i(TAG, "UDP socket ready for ${remoteAddr.hostAddress}:${config.remotePort}")
      }

      // Phase 1: HARD_RESET handshake
      performHardResetHandshake()

      // Phase 2: TLS handshake over OpenVPN control channel
      val sslContext = buildSslContext()
      val engine = sslContext.createSSLEngine(config.remoteHost, config.remotePort).apply {
        useClientMode = true
      }
      sslEngine = engine
      performTlsHandshake(engine)

      // Phase 3: Key Method 2 + Auth + PUSH_REQUEST / PUSH_REPLY
      val tunnelCfg = performKeyExchangeAndPush(engine)

      // Phase 4: Start userspace tunnel & bridge P_DATA packets (no VpnService)
      LogStore.i(TAG, "Tunnel ready (${tunnelCfg.localIp}/${tunnelCfg.prefixLength}) in SOCKS5-only mode")
      runDataPlane(tunnelCfg)
    } catch (e: Exception) {
      if (running.get()) {
        disconnectError = e.message ?: e::class.java.simpleName
        LogStore.e(TAG, "OpenVPN error: $disconnectError")
      }
    } finally {
      running.set(false)
      runCatching { udpSocket?.close() }
      runCatching { tcpSocket?.close() }
      onDisconnected(disconnectError)
    }
  }

  private fun initTlsWrapping() {
    val rawCrypt = config.tlsCryptKey
    val rawAuth = config.tlsAuthKey
    when {
      rawCrypt != null -> {
        tlsKeyBytes = parseOpenVpnStaticKey(rawCrypt)
        tlsAuthMode = TlsWrapMode.TLS_CRYPT
        LogStore.i(TAG, "Enabled tls-crypt control wrapping")
      }
      rawAuth != null -> {
        tlsKeyBytes = parseOpenVpnStaticKey(rawAuth)
        tlsAuthMode = TlsWrapMode.TLS_AUTH
        LogStore.i(TAG, "Enabled tls-auth (direction=${config.keyDirection ?: -1})")
      }
      else -> {
        tlsAuthMode = TlsWrapMode.NONE
      }
    }
  }

  private fun performHardResetHandshake() {
    LogStore.i(TAG, "Sending P_CONTROL_HARD_RESET_CLIENT_V2")
    var attempts = 0
    while (running.get() && remoteSessionId == null && attempts < 10) {
      attempts++
      sendControlPacket(
        opCode = P_CONTROL_HARD_RESET_CLIENT_V2,
        packetId = 0,
        payload = ByteArray(0),
        includeAck = false,
      )
      val pkt = receiveRawPacket(timeoutMs = 2_000) ?: continue
      val parsed = parseControlHeader(pkt) ?: continue
      if (parsed.opCode == P_CONTROL_HARD_RESET_SERVER_V2) {
        remoteSessionId = parsed.remoteSessionId
        expectedControlRecvId = (parsed.packetId ?: 0) + 1
        queueAck(parsed.packetId ?: 0)
        sendAckOnly()
        LogStore.i(TAG, "Received P_CONTROL_HARD_RESET_SERVER_V2 (session established)")
        return
      }
    }
    if (remoteSessionId == null) {
      throw IOException("Timed out waiting for OpenVPN server HARD_RESET_SERVER_V2")
    }
  }

  private fun performTlsHandshake(engine: SSLEngine) {
    LogStore.i(TAG, "Starting TLS handshake over OpenVPN control channel")
    engine.beginHandshake()
    var status = engine.handshakeStatus
    val emptyApp = ByteBuffer.allocate(0)
    val outNet = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(16 * 1024))
    val deadline = System.currentTimeMillis() + 25_000

    while (running.get() &&
      status != SSLEngineResult.HandshakeStatus.FINISHED &&
      status != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
    ) {
      if (System.currentTimeMillis() > deadline) {
        throw IOException("TLS handshake timed out (status=$status)")
      }
      when (status) {
        SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
          outNet.clear()
          val res = engine.wrap(emptyApp, outNet)
          if (outNet.position() > 0) {
            outNet.flip()
            val bytes = ByteArray(outNet.remaining())
            outNet.get(bytes)
            sendTlsChunks(bytes)
          }
          if (res.status == SSLEngineResult.Status.CLOSED) {
            throw IOException("TLS engine closed during handshake")
          }
          status = res.handshakeStatus
        }
        SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
          if (netInBuffer.position() == 0) {
            pumpControlPacketsUntilTlsData()
          }
          netInBuffer.flip()
          appInBuffer.clear()
          val res = engine.unwrap(netInBuffer, appInBuffer)
          netInBuffer.compact()
          if (appInBuffer.position() > 0) {
            appInBuffer.flip()
            val appBytes = ByteArray(appInBuffer.remaining())
            appInBuffer.get(appBytes)
            tlsDecryptedStream.write(appBytes)
          }
          if (res.status == SSLEngineResult.Status.CLOSED) {
            throw IOException("TLS engine closed during handshake")
          }
          status = res.handshakeStatus
          if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
            pumpControlPacketsUntilTlsData()
          }
        }
        SSLEngineResult.HandshakeStatus.NEED_TASK -> {
          var task: Runnable? = engine.delegatedTask
          while (task != null) {
            task.run()
            task = engine.delegatedTask
          }
          status = engine.handshakeStatus
        }
        else -> break
      }
    }
    LogStore.i(TAG, "TLS handshake completed (${engine.session.cipherSuite})")
  }

  private fun performKeyExchangeAndPush(engine: SSLEngine): TunnelConfig {
    val preMaster = ByteArray(48).also { secureRandom.nextBytes(it) }
    val clientRandom1 = ByteArray(32).also { secureRandom.nextBytes(it) }
    val clientRandom2 = ByteArray(32).also { secureRandom.nextBytes(it) }

    val protoOpt = if (config.protocol == "tcp") "TCPv4_CLIENT" else "UDPv4"
    val options = "V4,dev-type tun,link-mtu 1560,tun-mtu 1500,proto $protoOpt," +
      "cipher ${config.cipher},auth ${config.authDigest},keysize 256,key-method 2,tls-client\u0000"
    val peerInfo = "IV_VER=2.6.0\nIV_PLAT=android\nIV_PROTO=6\nIV_NCP=2\n" +
      "IV_CIPHERS=AES-256-GCM:AES-128-GCM:AES-256-CBC\n\u0000"

    val km2Out = ByteArrayOutputStream()
    val dos = DataOutputStream(km2Out)
    dos.writeInt(0) // 4-byte zero header
    dos.writeByte(2) // key method 2
    dos.write(preMaster)
    dos.write(clientRandom1)
    dos.write(clientRandom2)
    writeOpenVpnString(dos, options)
    writeOpenVpnString(dos, if (username.isNotEmpty()) "$username\u0000" else "")
    writeOpenVpnString(dos, if (password.isNotEmpty()) "$password\u0000" else "")
    writeOpenVpnString(dos, peerInfo)
    dos.flush()

    LogStore.i(TAG, "Sending Key Method 2 credentials and options")
    sendTlsApplicationData(engine, km2Out.toByteArray())

    // Read Server Key Method 2 reply
    val serverKm2 = readTlsApplicationData(engine, minBytes = 75)
    val dis = DataInputStream(ByteArrayInputStream(serverKm2))
    dis.readInt() // zero
    val method = dis.readUnsignedByte()
    if (method != 2) {
      throw IOException("Unsupported server key method: $method")
    }
    val serverRandom1 = ByteArray(32).also { dis.readFully(it) }
    val serverRandom2 = ByteArray(32).also { dis.readFully(it) }
    val serverOptsLen = dis.readUnsignedShort()
    val serverOptsBytes = ByteArray(serverOptsLen.coerceAtMost(dis.available()))
    dis.readFully(serverOptsBytes)
    val serverOpts = String(serverOptsBytes, Charsets.UTF_8).trimEnd('\u0000')
    LogStore.d(TAG, "Server options: $serverOpts")
    for (part in serverOpts.split(',')) {
      val tokens = part.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
      if (tokens.size >= 2) {
        when (tokens[0].lowercase()) {
          "cipher" -> negotiatedCipher = tokens[1].uppercase()
          "auth" -> if (!tokens[1].equals("[null-digest]", ignoreCase = true)) {
            negotiatedAuth = tokens[1].uppercase()
          }
          "tun-mtu" -> negotiatedMtu = tokens[1].toIntOrNull() ?: negotiatedMtu
        }
      }
    }
    if (dis.available() > 0) {
      val trailing = ByteArray(dis.available())
      dis.readFully(trailing)
      tlsDecryptedStream.write(trailing)
    }

    // Derive Master Secret & Key Expansion using TLS 1.0 PRF
    val masterSeed = "OpenVPN master secret".toByteArray(Charsets.US_ASCII) +
      clientRandom1 + serverRandom1
    val masterSecret = tls10Prf(preMaster, masterSeed, 48)

    val remoteSid = remoteSessionId ?: ByteArray(8)
    val expansionSeed = "OpenVPN key expansion".toByteArray(Charsets.US_ASCII) +
      clientRandom2 + serverRandom2 + localSessionId + remoteSid
    keyExpansion = tls10Prf(masterSecret, expansionSeed, 256)
    LogStore.i(TAG, "Derived OpenVPN data channel session keys")

    // Request PUSH_REPLY
    sendTlsApplicationData(engine, "PUSH_REQUEST\u0000".toByteArray(Charsets.US_ASCII))
    LogStore.i(TAG, "Sent PUSH_REQUEST, awaiting PUSH_REPLY")

    var pushReply: String? = null
    val deadline = System.currentTimeMillis() + 12_000
    while (running.get() && System.currentTimeMillis() < deadline) {
      val chunk = runCatching { readTlsApplicationData(engine, minBytes = 1, timeoutMs = 2_000) }.getOrNull()
      if (chunk != null) {
        val text = String(chunk, Charsets.UTF_8)
        if (text.contains("AUTH_FAILED")) {
          throw IOException("Authentication failed (AUTH_FAILED from OpenVPN server)")
        }
        val idx = text.indexOf("PUSH_REPLY")
        if (idx >= 0) {
          pushReply = text.substring(idx).trimEnd('\u0000')
          break
        }
      } else {
        sendTlsApplicationData(engine, "PUSH_REQUEST\u0000".toByteArray(Charsets.US_ASCII))
      }
    }

    val reply = pushReply ?: throw IOException("Timed out waiting for PUSH_REPLY")
    LogStore.i(TAG, "Received $reply")
    return parsePushReply(reply)
  }

  private fun parsePushReply(reply: String): TunnelConfig {
    var localIp = "10.8.0.2"
    var prefix = 24
    var gateway: String? = null
    val dns = mutableListOf<String>()

    val parts = reply.split(',')
    for (part in parts) {
      val tokens = part.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
      if (tokens.isEmpty()) continue
      when (tokens[0]) {
        "ifconfig" -> {
          if (tokens.size >= 3) {
            localIp = tokens[1]
            prefix = netmaskToPrefix(tokens[2])
          }
        }
        "route-gateway" -> {
          if (tokens.size >= 2) gateway = tokens[1]
        }
        "dhcp-option" -> {
          if (tokens.size >= 3 && tokens[1].equals("DNS", ignoreCase = true)) {
            dns.add(tokens[2])
          }
        }
        "cipher" -> {
          if (tokens.size >= 2) negotiatedCipher = tokens[1].uppercase()
        }
        "peer-id" -> {
          if (tokens.size >= 2) peerId = tokens[1].toIntOrNull()
        }
      }
    }
    return TunnelConfig(
      localIp = localIp,
      prefixLength = prefix,
      dnsServers = dns.ifEmpty { listOf("1.1.1.1", "8.8.8.8") },
      gateway = gateway,
      mtu = negotiatedMtu,
    )
  }

  private fun runDataPlane(tunnelCfg: TunnelConfig) {
    val keys = keyExpansion ?: throw IllegalStateException("Session keys not initialized")
    val isGcm = negotiatedCipher.contains("GCM")
    val keyLen = if (negotiatedCipher.contains("128")) 16 else 32
    val (hmacAlg, hmacLen) = hmacSpec(negotiatedAuth)
    LogStore.i(TAG, "Data channel active: cipher=$negotiatedCipher, auth=$negotiatedAuth, peerId=$peerId, mtu=$negotiatedMtu")
    val encKey = SecretKeySpec(keys.copyOfRange(0, keyLen), "AES")
    val encIvSalt = keys.copyOfRange(64, 72)
    val encHmacKey = SecretKeySpec(keys.copyOfRange(64, 64 + hmacLen), hmacAlg)
    val decKey = SecretKeySpec(keys.copyOfRange(128, 128 + keyLen), "AES")
    val decIvSalt = keys.copyOfRange(192, 200)
    val decHmacKey = SecretKeySpec(keys.copyOfRange(192, 192 + hmacLen), hmacAlg)

    val sendLock = Any()
    val sendIpPacket: (ByteArray) -> Unit = { ipPacket ->
      if (running.get()) {
        val encrypted = synchronized(sendLock) {
          encryptDataPacket(ipPacket, isGcm, encKey, encIvSalt, encHmacKey, hmacAlg)
        }
        sendRawPacket(encrypted)
      }
    }

    val onInboundIpPacket = onTunnelReady(tunnelCfg, sendIpPacket)

    // Keepalive thread
    val keepalive = Thread {
      while (running.get()) {
        try {
          Thread.sleep(10_000)
          if (!running.get()) break
          val pkt = synchronized(sendLock) {
            encryptDataPacket(PING_PAYLOAD, isGcm, encKey, encIvSalt, encHmacKey, hmacAlg)
          }
          sendRawPacket(pkt)
        } catch (_: InterruptedException) {
          break
        } catch (_: Exception) {
          // Ignore transient keepalive error
        }
      }
    }.apply {
      isDaemon = true
      name = "OpenVPN-Keepalive"
    }
    threads.add(keepalive)
    keepalive.start()

    // Reader loop: OpenVPN socket -> decrypt -> UserspaceNetStack
    var decryptErrors = 0
    while (running.get()) {
      val raw = receiveRawPacket(timeoutMs = 5_000, throwOnEof = true) ?: continue
      if (raw.isEmpty()) continue
      val op = (raw[0].toInt() and 0xFF) ushr 3
      when (op) {
        P_DATA_V1, P_DATA_V2 -> {
          val plain = try {
            decryptDataPacket(raw, op, isGcm, decKey, decIvSalt, decHmacKey, hmacAlg, hmacLen)
          } catch (e: Exception) {
            if (decryptErrors < 5) {
              decryptErrors++
              LogStore.d(TAG, "Decrypt failed: ${e.message}")
            }
            null
          }
          if (plain == null) {
            if (decryptErrors < 5) {
              decryptErrors++
              LogStore.d(TAG, "Decrypt returned null (op=$op, len=${raw.size})")
            }
            continue
          }
          if (plain.contentEquals(PING_PAYLOAD)) continue
          if (plain.isNotEmpty()) {
            onInboundIpPacket(plain)
          }
        }
        P_CONTROL_V1 -> {
          parseControlHeader(raw)?.let { parsed ->
            parsed.packetId?.let {
              queueAck(it)
              sendAckOnly()
            }
          }
        }
      }
    }
  }

  private fun encryptDataPacket(
    plaintext: ByteArray,
    isGcm: Boolean,
    encKey: SecretKeySpec,
    encIvSalt: ByteArray,
    encHmacKey: SecretKeySpec,
    hmacAlg: String,
  ): ByteArray {
    val pktId = dataSendPacketId.getAndIncrement()
    val pidBytes = ByteBuffer.allocate(4).putInt(pktId).array()
    val useV2 = peerId != null
    val header = if (useV2) {
      val pid24 = peerId!!
      byteArrayOf(
        ((P_DATA_V2 shl 3) or 0).toByte(),
        ((pid24 ushr 16) and 0xFF).toByte(),
        ((pid24 ushr 8) and 0xFF).toByte(),
        (pid24 and 0xFF).toByte(),
      )
    } else {
      byteArrayOf(((P_DATA_V1 shl 3) or 0).toByte())
    }

    return if (isGcm) {
      val iv = ByteArray(12)
      System.arraycopy(pidBytes, 0, iv, 0, 4)
      System.arraycopy(encIvSalt, 0, iv, 4, 8)
      val aad = if (useV2) header + pidBytes else pidBytes
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, encKey, GCMParameterSpec(128, iv))
      cipher.updateAAD(aad)
      val ciphertext = cipher.doFinal(plaintext)
      header + pidBytes + ciphertext
    } else {
      val iv = ByteArray(16).also { secureRandom.nextBytes(it) }
      val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
      cipher.init(Cipher.ENCRYPT_MODE, encKey, IvParameterSpec(iv))
      val ciphertext = cipher.doFinal(pidBytes + plaintext)
      val mac = Mac.getInstance(hmacAlg).apply { init(encHmacKey) }
      mac.update(iv)
      mac.update(ciphertext)
      val tag = mac.doFinal()
      header + tag + iv + ciphertext
    }
  }

  private fun decryptDataPacket(
    raw: ByteArray,
    op: Int,
    isGcm: Boolean,
    decKey: SecretKeySpec,
    decIvSalt: ByteArray,
    decHmacKey: SecretKeySpec,
    hmacAlg: String,
    hmacLen: Int,
  ): ByteArray? {
    val headerLen = if (op == P_DATA_V2) 4 else 1
    if (raw.size <= headerLen + 4) return null
    val header = raw.copyOfRange(0, headerLen)
    return if (isGcm) {
      val pidBytes = raw.copyOfRange(headerLen, headerLen + 4)
      val ciphertext = raw.copyOfRange(headerLen + 4, raw.size)
      val iv = ByteArray(12)
      System.arraycopy(pidBytes, 0, iv, 0, 4)
      System.arraycopy(decIvSalt, 0, iv, 4, 8)
      val aad = if (op == P_DATA_V2) header + pidBytes else pidBytes
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, decKey, GCMParameterSpec(128, iv))
      cipher.updateAAD(aad)
      cipher.doFinal(ciphertext)
    } else {
      if (raw.size <= headerLen + hmacLen + 16) return null
      val tag = raw.copyOfRange(headerLen, headerLen + hmacLen)
      val iv = raw.copyOfRange(headerLen + hmacLen, headerLen + hmacLen + 16)
      val ciphertext = raw.copyOfRange(headerLen + hmacLen + 16, raw.size)
      val mac = Mac.getInstance(hmacAlg).apply { init(decHmacKey) }
      mac.update(iv)
      mac.update(ciphertext)
      val expectedTag = mac.doFinal()
      if (!MessageDigest.isEqual(tag, expectedTag)) return null
      val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
      cipher.init(Cipher.DECRYPT_MODE, decKey, IvParameterSpec(iv))
      val plainWithId = cipher.doFinal(ciphertext)
      if (plainWithId.size < 4) return null
      plainWithId.copyOfRange(4, plainWithId.size)
    }
  }

  private fun sendTlsChunks(tlsBytes: ByteArray) {
    var offset = 0
    while (offset < tlsBytes.size) {
      val chunkLen = minOf(1024, tlsBytes.size - offset)
      val chunk = tlsBytes.copyOfRange(offset, offset + chunkLen)
      val pid = controlSendPacketId.getAndIncrement()
      sendControlPacket(P_CONTROL_V1, pid, chunk, includeAck = true)
      offset += chunkLen
    }
  }

  private fun sendTlsApplicationData(engine: SSLEngine, data: ByteArray) {
    val src = ByteBuffer.wrap(data)
    val dst = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(16 * 1024))
    while (src.hasRemaining()) {
      dst.clear()
      engine.wrap(src, dst)
      if (dst.position() > 0) {
        dst.flip()
        val bytes = ByteArray(dst.remaining())
        dst.get(bytes)
        sendTlsChunks(bytes)
      }
    }
  }

  private fun readTlsApplicationData(
    engine: SSLEngine,
    minBytes: Int,
    timeoutMs: Int = 10_000,
  ): ByteArray {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (running.get() && tlsDecryptedStream.size() < minBytes) {
      if (System.currentTimeMillis() > deadline) {
        throw IOException("Timed out waiting for TLS application data")
      }
      if (netInBuffer.position() == 0) {
        pumpControlPacketsUntilTlsData(timeoutMs = 1_500)
      }
      netInBuffer.flip()
      appInBuffer.clear()
      val res = engine.unwrap(netInBuffer, appInBuffer)
      netInBuffer.compact()
      if (appInBuffer.position() > 0) {
        appInBuffer.flip()
        val bytes = ByteArray(appInBuffer.remaining())
        appInBuffer.get(bytes)
        tlsDecryptedStream.write(bytes)
      }
      if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
        pumpControlPacketsUntilTlsData(timeoutMs = 1_500)
      }
    }
    val result = tlsDecryptedStream.toByteArray()
    tlsDecryptedStream.reset()
    return result
  }

  private fun pumpControlPacketsUntilTlsData(timeoutMs: Int = 2_000) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (running.get() && System.currentTimeMillis() < deadline) {
      val raw = receiveRawPacket(timeoutMs = 1_000) ?: continue
      val parsed = parseControlHeader(raw) ?: continue
      if (parsed.opCode == P_CONTROL_HARD_RESET_SERVER_V2 && parsed.packetId != null) {
        queueAck(parsed.packetId)
        sendAckOnly()
        continue
      }
      if (parsed.opCode == P_CONTROL_V1 && parsed.packetId != null) {
        LogStore.d(TAG, "Recv P_CONTROL_V1 pid=${parsed.packetId} (${parsed.payload.size}B)")
        queueAck(parsed.packetId)
        sendAckOnly()
        reassemblyBuffer[parsed.packetId] = parsed.payload
        var appended = false
        while (reassemblyBuffer.containsKey(expectedControlRecvId)) {
          val piece = reassemblyBuffer.remove(expectedControlRecvId)!!
          expectedControlRecvId++
          ensureNetInCapacity(piece.size)
          netInBuffer.put(piece)
          appended = true
        }
        if (appended) return
      }
    }
  }

  private fun ensureNetInCapacity(extra: Int) {
    if (netInBuffer.remaining() >= extra) return
    val newBuf = ByteBuffer.allocate(netInBuffer.capacity() + extra + 8192)
    netInBuffer.flip()
    newBuf.put(netInBuffer)
    netInBuffer = newBuf
  }

  private fun sendAckOnly() {
    if (pendingAcks.isEmpty()) return
    sendControlPacket(P_ACK_V1, packetId = null, payload = ByteArray(0), includeAck = true)
  }

  private fun queueAck(packetId: Int) {
    synchronized(pendingAcks) {
      if (!pendingAcks.contains(packetId)) {
        pendingAcks.add(packetId)
      }
    }
  }

  private fun sendControlPacket(
    opCode: Int,
    packetId: Int?,
    payload: ByteArray,
    includeAck: Boolean,
  ) {
    val opByte = ((opCode shl 3) or 0).toByte()
    val acks: List<Int> = synchronized(pendingAcks) {
      if (!includeAck || remoteSessionId == null) emptyList()
      else {
        val copy = pendingAcks.take(4)
        repeat(copy.size) { pendingAcks.removeAt(0) }
        copy
      }
    }

    val bodyOut = ByteArrayOutputStream()
    val bodyDos = DataOutputStream(bodyOut)
    bodyDos.writeByte(acks.size)
    for (ack in acks) {
      bodyDos.writeInt(ack)
    }
    if (acks.isNotEmpty() && remoteSessionId != null) {
      bodyDos.write(remoteSessionId!!)
    }
    if (packetId != null && opCode != P_ACK_V1) {
      bodyDos.writeInt(packetId)
      bodyDos.write(payload)
    }
    bodyDos.flush()
    val bodyBytes = bodyOut.toByteArray()

    val packet = when (tlsAuthMode) {
      TlsWrapMode.NONE -> {
        byteArrayOf(opByte) + localSessionId + bodyBytes
      }
      TlsWrapMode.TLS_AUTH -> {
        val keys = tlsKeyBytes!!
        val (hmacAlg, hmacLen) = hmacSpec(config.authDigest)
        val hmacOffset = if (config.keyDirection == 1) 192 else 64
        val hmacKey = SecretKeySpec(keys.copyOfRange(hmacOffset, hmacOffset + hmacLen), hmacAlg)
        val replayHdr = ByteBuffer.allocate(8)
          .putInt(replayPacketId.getAndIncrement())
          .putInt((System.currentTimeMillis() / 1000L).toInt())
          .array()
        val macInput = replayHdr + byteArrayOf(opByte) + localSessionId + bodyBytes
        val mac = Mac.getInstance(hmacAlg).apply { init(hmacKey) }.doFinal(macInput)
        byteArrayOf(opByte) + localSessionId + mac + replayHdr + bodyBytes
      }
      TlsWrapMode.TLS_CRYPT -> {
        val keys = tlsKeyBytes!!
        val cipherKey = SecretKeySpec(keys.copyOfRange(0, 32), "AES")
        val hmacKey = SecretKeySpec(keys.copyOfRange(64, 96), "HmacSHA256")
        val replayHdr = ByteBuffer.allocate(8)
          .putInt(replayPacketId.getAndIncrement())
          .putInt((System.currentTimeMillis() / 1000L).toInt())
          .array()
        val header = byteArrayOf(opByte) + localSessionId + replayHdr
        val mac = Mac.getInstance("HmacSHA256").apply {
          init(hmacKey)
          update(header)
          update(bodyBytes)
        }.doFinal()
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, cipherKey, IvParameterSpec(mac.copyOfRange(0, 16)))
        val encrypted = cipher.doFinal(bodyBytes)
        header + mac + encrypted
      }
    }
    sendRawPacket(packet)
  }

  private fun parseControlHeader(raw: ByteArray): ParsedControlPacket? {
    if (raw.size < 10) return null
    val opCode = (raw[0].toInt() and 0xFF) ushr 3
    if (opCode == P_DATA_V1 || opCode == P_DATA_V2) return null

    val remoteSid = raw.copyOfRange(1, 9)
    val body: ByteArray = when (tlsAuthMode) {
      TlsWrapMode.NONE -> raw.copyOfRange(9, raw.size)
      TlsWrapMode.TLS_AUTH -> {
        val (_, hmacLen) = hmacSpec(config.authDigest)
        val minLen = 9 + hmacLen + 8
        if (raw.size < minLen) return null
        raw.copyOfRange(minLen, raw.size)
      }
      TlsWrapMode.TLS_CRYPT -> {
        val minLen = 17 + 32
        if (raw.size < minLen) return null
        val header = raw.copyOfRange(0, 17)
        val tag = raw.copyOfRange(17, 49)
        val ciphertext = raw.copyOfRange(49, raw.size)
        val keys = tlsKeyBytes!!
        val cipherKey = SecretKeySpec(keys.copyOfRange(128, 160), "AES")
        val hmacKey = SecretKeySpec(keys.copyOfRange(192, 224), "HmacSHA256")
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, cipherKey, IvParameterSpec(tag.copyOfRange(0, 16)))
        val plain = cipher.doFinal(ciphertext)
        val expected = Mac.getInstance("HmacSHA256").apply {
          init(hmacKey)
          update(header)
          update(plain)
        }.doFinal()
        if (!MessageDigest.isEqual(tag, expected)) return null
        plain
      }
    }

    if (body.isEmpty()) return null
    val dis = DataInputStream(ByteArrayInputStream(body))
    val ackCount = dis.readUnsignedByte()
    repeat(ackCount) {
      if (dis.available() < 4) return null
      dis.readInt()
    }
    if (ackCount > 0) {
      if (dis.available() < 8) return null
      val ackSid = ByteArray(8)
      dis.readFully(ackSid)
    }
    val packetId = if (opCode != P_ACK_V1 && dis.available() >= 4) dis.readInt() else null
    val remaining = ByteArray(dis.available())
    dis.readFully(remaining)
    return ParsedControlPacket(opCode, remoteSid, packetId, remaining)
  }

  private fun sendRawPacket(packet: ByteArray) {
    val udp = udpSocket
    if (udp != null) {
      udp.send(DatagramPacket(packet, packet.size))
      return
    }
    val tcp = tcpSocket ?: throw IOException("Transport socket is closed")
    synchronized(tcp) {
      val dos = DataOutputStream(tcp.getOutputStream())
      dos.writeShort(packet.size)
      dos.write(packet)
      dos.flush()
    }
  }

  private fun receiveRawPacket(timeoutMs: Int, throwOnEof: Boolean = false): ByteArray? {
    val udp = udpSocket
    if (udp != null) {
      return try {
        udp.soTimeout = timeoutMs
        val buf = ByteArray(4096)
        val pkt = DatagramPacket(buf, buf.size)
        udp.receive(pkt)
        buf.copyOfRange(0, pkt.length)
      } catch (_: IOException) {
        null
      }
    }
    val tcp = tcpSocket ?: return null
    return try {
      tcp.soTimeout = timeoutMs
      val dis = DataInputStream(tcp.getInputStream())
      val len = dis.readUnsignedShort()
      val buf = ByteArray(len)
      dis.readFully(buf)
      buf
    } catch (_: java.net.SocketTimeoutException) {
      null
    } catch (e: IOException) {
      if (throwOnEof && running.get()) throw e else null
    }
  }

  private fun buildSslContext(): SSLContext {
    val certFactory = CertificateFactory.getInstance("X.509")
    val trustManagers: Array<TrustManager> = if (config.caPem != null) {
      val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
      val certs = certFactory.generateCertificates(ByteArrayInputStream(config.caPem.toByteArray()))
      certs.forEachIndexed { idx, cert -> ks.setCertificateEntry("ca-$idx", cert) }
      val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
      tmf.init(ks)
      tmf.trustManagers
    } else {
      arrayOf(
        object : X509TrustManager {
          override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
          override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
          override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
      )
    }

    val keyManagers = if (config.certPem != null && config.keyPem != null) {
      val cert = certFactory.generateCertificate(ByteArrayInputStream(config.certPem.toByteArray()))
      val privateKey = parsePrivateKey(config.keyPem)
      val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setKeyEntry("client", privateKey, CharArray(0), arrayOf(cert))
      }
      val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
      kmf.init(ks, CharArray(0))
      kmf.keyManagers
    } else {
      null
    }

    return SSLContext.getInstance("TLS").apply {
      init(keyManagers, trustManagers, secureRandom)
    }
  }

  private fun parsePrivateKey(pem: String): PrivateKey {
    val isPkcs1Rsa = pem.contains("BEGIN RSA PRIVATE KEY")
    val stripped = pem
      .replace(Regex("-----BEGIN [A-Z0-9 ]+-----"), "")
      .replace(Regex("-----END [A-Z0-9 ]+-----"), "")
      .replace(Regex("\\s+"), "")
    val rawDer = Base64.getDecoder().decode(stripped)
    val pkcs8Der = if (isPkcs1Rsa) wrapPkcs1InPkcs8(rawDer) else rawDer
    for (alg in listOf("RSA", "EC")) {
      val key = runCatching { KeyFactory.getInstance(alg).generatePrivate(PKCS8EncodedKeySpec(pkcs8Der)) }.getOrNull()
      if (key != null) return key
    }
    throw IOException("Unsupported client private key format")
  }

  private fun wrapPkcs1InPkcs8(pkcs1: ByteArray): ByteArray {
    // ASN.1 Sequence: version=0, AlgorithmIdentifier(rsaEncryption, NULL), OCTET STRING(pkcs1)
    val algId = byteArrayOf(
      0x30, 0x0D,
      0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
      0x05, 0x00,
    )
    val version = byteArrayOf(0x02, 0x01, 0x00)
    val octetHeader = encodeAsn1Header(0x04, pkcs1.size)
    val innerLen = version.size + algId.size + octetHeader.size + pkcs1.size
    val seqHeader = encodeAsn1Header(0x30, innerLen)
    return seqHeader + version + algId + octetHeader + pkcs1
  }

  private fun encodeAsn1Header(tag: Int, length: Int): ByteArray {
    return when {
      length < 128 -> byteArrayOf(tag.toByte(), length.toByte())
      length < 256 -> byteArrayOf(tag.toByte(), 0x81.toByte(), length.toByte())
      else -> byteArrayOf(
        tag.toByte(),
        0x82.toByte(),
        ((length ushr 8) and 0xFF).toByte(),
        (length and 0xFF).toByte(),
      )
    }
  }

  private fun parseOpenVpnStaticKey(block: String): ByteArray {
    val hex = block.lines()
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("-") }
      .joinToString("")
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
      out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    if (out.size < 256) {
      throw IOException("Invalid OpenVPN static key length (${out.size} bytes, expected 256)")
    }
    return out
  }

  private fun tls10Prf(secret: ByteArray, seed: ByteArray, length: Int): ByteArray {
    val half = (secret.size + 1) / 2
    val s1 = secret.copyOfRange(0, half)
    val s2 = secret.copyOfRange(secret.size - half, secret.size)
    val pMd5 = pHash("HmacMD5", s1, seed, length)
    val pSha1 = pHash("HmacSHA1", s2, seed, length)
    return ByteArray(length) { i -> (pMd5[i].toInt() xor pSha1[i].toInt()).toByte() }
  }

  private fun pHash(algorithm: String, secret: ByteArray, seed: ByteArray, length: Int): ByteArray {
    val key = SecretKeySpec(secret, algorithm)
    val out = ByteArrayOutputStream()
    var a = seed
    while (out.size() < length) {
      a = Mac.getInstance(algorithm).apply { init(key) }.doFinal(a)
      val block = Mac.getInstance(algorithm).apply {
        init(key)
        update(a)
        update(seed)
      }.doFinal()
      out.write(block)
    }
    return out.toByteArray().copyOfRange(0, length)
  }

  private fun writeOpenVpnString(dos: DataOutputStream, text: String) {
    val bytes = text.toByteArray(Charsets.UTF_8)
    dos.writeShort(bytes.size)
    dos.write(bytes)
  }

  private fun netmaskToPrefix(mask: String): Int {
    val parts = mask.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4) return 24
    var value = 0
    for (part in parts) {
      value = (value shl 8) or (part and 0xFF)
    }
    return Integer.bitCount(value)
  }

  private fun hmacSpec(digest: String): Pair<String, Int> = when (digest.uppercase()) {
    "SHA1" -> "HmacSHA1" to 20
    "SHA384" -> "HmacSHA384" to 48
    "SHA512" -> "HmacSHA512" to 64
    else -> "HmacSHA256" to 32
  }

  private enum class TlsWrapMode { NONE, TLS_AUTH, TLS_CRYPT }

  private data class ParsedControlPacket(
    val opCode: Int,
    val remoteSessionId: ByteArray,
    val packetId: Int?,
    val payload: ByteArray,
  )

  companion object {
    private const val TAG = "OpenVPN"
    private const val P_CONTROL_V1 = 4
    private const val P_ACK_V1 = 5
    private const val P_DATA_V1 = 6
    private const val P_CONTROL_HARD_RESET_CLIENT_V2 = 7
    private const val P_CONTROL_HARD_RESET_SERVER_V2 = 8
    private const val P_DATA_V2 = 9

    private val PING_PAYLOAD = byteArrayOf(
      0x2A, 0x18, 0x7B, 0xF3.toByte(), 0x64, 0x1E, 0xB4.toByte(), 0xCB.toByte(),
      0x07, 0xED.toByte(), 0x2D, 0x0A, 0x98.toByte(), 0x1F, 0xC7.toByte(), 0x48,
    )
  }
}
