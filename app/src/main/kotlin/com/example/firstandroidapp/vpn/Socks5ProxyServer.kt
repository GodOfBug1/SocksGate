package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.LogStore
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class Socks5ProxyServer(
  private val listenAddress: String,
  private val listenPort: Int,
  private val dialer: TunnelDialer = DirectTcpDialer,
  private val authUsername: String = "",
  private val authPassword: String = "",
  private val onTraffic: (bytesIn: Long, bytesOut: Long) -> Unit = { inB, outB ->
    EngineStateHolder.addTraffic(inB, outB)
  },
  private val onConnOpened: () -> Unit = { EngineStateHolder.onConnectionOpened() },
  private val onConnClosed: () -> Unit = { EngineStateHolder.onConnectionClosed() },
) {
  private val running = AtomicBoolean(false)
  private var serverSocket: ServerSocket? = null
  private val activeConnections = ConcurrentHashMap.newKeySet<Closeable>()
  private var executor: ExecutorService? = null

  val boundPort: Int
    get() = serverSocket?.localPort ?: listenPort

  fun start() {
    if (!running.compareAndSet(false, true)) return
    val bindAddr = InetAddress.getByName(listenAddress)
    val server = ServerSocket().apply {
      reuseAddress = true
      bind(InetSocketAddress(bindAddr, listenPort), 50)
    }
    serverSocket = server
    val pool = Executors.newCachedThreadPool()
    executor = pool

    LogStore.i(TAG, "SOCKS5 proxy listening on $listenAddress:${server.localPort}")

    pool.execute {
      while (running.get() && !server.isClosed) {
        try {
          val client = server.accept()
          activeConnections.add(client)
          pool.execute { handleClient(client, pool) }
        } catch (e: IOException) {
          if (running.get()) {
            LogStore.w(TAG, "Accept error: ${e.message}")
          }
        }
      }
    }
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    runCatching { serverSocket?.close() }
    serverSocket = null
    for (conn in activeConnections) {
      runCatching { conn.close() }
    }
    activeConnections.clear()
    executor?.shutdownNow()
    executor = null
    LogStore.i(TAG, "SOCKS5 proxy stopped")
  }

  private fun handleClient(client: Socket, pool: ExecutorService) {
    var remote: TunnelConnection? = null
    onConnOpened()
    try {
      client.soTimeout = 30_000
      val input = DataInputStream(client.getInputStream())
      val output = client.getOutputStream()

      // 1. Greeting: VER, NMETHODS, METHODS...
      val ver = input.readUnsignedByte()
      if (ver != SOCKS_VERSION) {
        return
      }
      val nMethods = input.readUnsignedByte()
      val methods = ByteArray(nMethods)
      input.readFully(methods)

      val requireAuth = authUsername.isNotEmpty() || authPassword.isNotEmpty()
      if (requireAuth) {
        if (!methods.contains(AUTH_USER_PASS.toByte())) {
          output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NO_ACCEPTABLE.toByte()))
          output.flush()
          return
        }
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_USER_PASS.toByte()))
        output.flush()

        val subVer = input.readUnsignedByte()
        val uLen = input.readUnsignedByte()
        val uBytes = ByteArray(uLen)
        input.readFully(uBytes)
        val pLen = input.readUnsignedByte()
        val pBytes = ByteArray(pLen)
        input.readFully(pBytes)

        val expectedUser = authUsername.toByteArray(Charsets.UTF_8)
        val expectedPass = authPassword.toByteArray(Charsets.UTF_8)
        val valid = subVer == AUTH_SUBNEG_VERSION &&
          MessageDigest.isEqual(uBytes, expectedUser) &&
          MessageDigest.isEqual(pBytes, expectedPass)

        if (!valid) {
          output.write(byteArrayOf(AUTH_SUBNEG_VERSION.toByte(), AUTH_STATUS_FAIL.toByte()))
          output.flush()
          LogStore.w(TAG, "SOCKS5 authentication failed")
          return
        }
        output.write(byteArrayOf(AUTH_SUBNEG_VERSION.toByte(), AUTH_STATUS_OK.toByte()))
        output.flush()
      } else {
        if (!methods.contains(AUTH_NONE.toByte())) {
          output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NO_ACCEPTABLE.toByte()))
          output.flush()
          return
        }
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NONE.toByte()))
        output.flush()
      }

      // 2. Request: VER, CMD, RSV, ATYP, DST.ADDR, DST.PORT
      val reqVer = input.readUnsignedByte()
      val cmd = input.readUnsignedByte()
      input.readUnsignedByte() // RSV
      val atyp = input.readUnsignedByte()

      if (reqVer != SOCKS_VERSION) return

      val targetHost: String = when (atyp) {
        ATYP_IPV4 -> {
          val addr = ByteArray(4)
          input.readFully(addr)
          InetAddress.getByAddress(addr).hostAddress ?: return
        }
        ATYP_DOMAIN -> {
          val len = input.readUnsignedByte()
          val domain = ByteArray(len)
          input.readFully(domain)
          String(domain, Charsets.US_ASCII)
        }
        ATYP_IPV6 -> {
          val addr = ByteArray(16)
          input.readFully(addr)
          InetAddress.getByAddress(addr).hostAddress ?: return
        }
        else -> {
          sendReply(output, REP_ADDRESS_TYPE_NOT_SUPPORTED)
          return
        }
      }

      val targetPort = input.readUnsignedShort()
      if (cmd != CMD_CONNECT) {
        sendReply(output, REP_COMMAND_NOT_SUPPORTED)
        return
      }

      remote = try {
        dialer.connect(targetHost, targetPort, 15_000)
      } catch (e: IOException) {
        LogStore.w(TAG, "CONNECT $targetHost:$targetPort failed: ${e.message}")
        sendReply(output, REP_CONNECTION_REFUSED)
        return
      }
      activeConnections.add(remote)

      // Clear handshake timeout for streaming data
      client.soTimeout = 0

      sendReply(output, REP_SUCCEEDED)

      val remoteConn = remote
      val upstreamFuture = pool.submit {
        relay(client.getInputStream(), remoteConn.outputStream, isOutbound = true)
        runCatching { remoteConn.outputStream.close() }
      }
      relay(remoteConn.inputStream, output, isOutbound = false)
      runCatching { client.shutdownOutput() }
      runCatching { upstreamFuture.get() }
    } catch (_: IOException) {
      // Connection closed or reset
    } finally {
      activeConnections.remove(client)
      runCatching { client.close() }
      if (remote != null) {
        activeConnections.remove(remote)
        runCatching { remote.close() }
      }
      onConnClosed()
    }
  }

  private fun relay(src: InputStream, dst: OutputStream, isOutbound: Boolean) {
    val buffer = ByteArray(16 * 1024)
    try {
      while (running.get()) {
        val read = src.read(buffer)
        if (read <= 0) break
        dst.write(buffer, 0, read)
        dst.flush()
        if (isOutbound) {
          onTraffic(0L, read.toLong())
        } else {
          onTraffic(read.toLong(), 0L)
        }
      }
    } catch (_: IOException) {
      // Stream closed
    }
  }

  private fun sendReply(output: OutputStream, rep: Int) {
    val reply = byteArrayOf(
      SOCKS_VERSION.toByte(),
      rep.toByte(),
      0x00,
      ATYP_IPV4.toByte(),
      0, 0, 0, 0,
      0, 0,
    )
    runCatching {
      output.write(reply)
      output.flush()
    }
  }

  companion object {
    private const val TAG = "SOCKS5"
    private const val SOCKS_VERSION = 0x05
    private const val AUTH_NONE = 0x00
    private const val AUTH_USER_PASS = 0x02
    private const val AUTH_NO_ACCEPTABLE = 0xFF
    private const val AUTH_SUBNEG_VERSION = 0x01
    private const val AUTH_STATUS_OK = 0x00
    private const val AUTH_STATUS_FAIL = 0x01
    private const val CMD_CONNECT = 0x01
    private const val ATYP_IPV4 = 0x01
    private const val ATYP_DOMAIN = 0x03
    private const val ATYP_IPV6 = 0x04
    private const val REP_SUCCEEDED = 0x00
    private const val REP_CONNECTION_REFUSED = 0x05
    private const val REP_COMMAND_NOT_SUPPORTED = 0x07
    private const val REP_ADDRESS_TYPE_NOT_SUPPORTED = 0x08
  }
}

class Socks5UpstreamDialer(
  private val proxyHost: String,
  private val proxyPort: Int,
) : TunnelDialer {
  override fun connect(host: String, port: Int, timeoutMs: Int): TunnelConnection {
    val sock = Socket()
    try {
      sock.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
      sock.soTimeout = timeoutMs
      val out = sock.getOutputStream()
      val inp = DataInputStream(sock.getInputStream())

      out.write(byteArrayOf(0x05, 0x01, 0x00))
      out.flush()
      val methodReply = ByteArray(2)
      inp.readFully(methodReply)
      if (methodReply[0].toInt() != 0x05 || methodReply[1].toInt() != 0x00) {
        throw IOException("Upstream SOCKS5 greeting rejected")
      }

      val domain = host.toByteArray(Charsets.UTF_8)
      if (domain.size > 255) {
        throw IOException("Target host name too long for SOCKS5")
      }
      val req = ByteArray(4 + 1 + domain.size + 2)
      req[0] = 0x05
      req[1] = 0x01
      req[2] = 0x00
      req[3] = 0x03
      req[4] = domain.size.toByte()
      System.arraycopy(domain, 0, req, 5, domain.size)
      req[5 + domain.size] = ((port ushr 8) and 0xFF).toByte()
      req[6 + domain.size] = (port and 0xFF).toByte()
      out.write(req)
      out.flush()

      val header = ByteArray(4)
      inp.readFully(header)
      if (header[1].toInt() != 0x00) {
        throw IOException("Upstream SOCKS5 CONNECT failed (${header[1].toInt() and 0xFF})")
      }
      when (header[3].toInt() and 0xFF) {
        0x01 -> inp.readFully(ByteArray(6))
        0x03 -> {
          val dlen = inp.readUnsignedByte()
          inp.readFully(ByteArray(dlen + 2))
        }
        0x04 -> inp.readFully(ByteArray(18))
      }
      sock.soTimeout = 0

      return object : TunnelConnection {
        override val inputStream: InputStream = sock.getInputStream()
        override val outputStream: OutputStream = sock.getOutputStream()
        override fun close() = sock.close()
      }
    } catch (e: Exception) {
      runCatching { sock.close() }
      if (e is IOException) throw e
      throw IOException("Upstream SOCKS5 error: ${e.message}", e)
    }
  }
}
