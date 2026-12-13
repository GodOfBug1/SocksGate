package com.socksgate.vpn

import com.socksgate.data.LogStore
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
      when (cmd) {
        CMD_CONNECT -> {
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
        }
        CMD_UDP_ASSOCIATE -> {
          handleUdpAssociate(client, input, output, pool)
        }
        else -> {
          sendReply(output, REP_COMMAND_NOT_SUPPORTED)
          return
        }
      }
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

  private fun handleUdpAssociate(
    client: Socket,
    input: DataInputStream,
    output: OutputStream,
    pool: ExecutorService,
  ) {
    val bindIp = client.localAddress?.takeIf { !it.isAnyLocalAddress }
      ?: InetAddress.getByName("127.0.0.1")
    val clientUdp = try {
      DatagramSocket(0, bindIp).apply {
        runCatching {
          sendBufferSize = 1024 * 1024
          receiveBufferSize = 1024 * 1024
        }
      }
    } catch (e: IOException) {
      LogStore.w(TAG, "UDP ASSOCIATE bind failed: ${e.message}")
      sendReply(output, REP_GENERAL_FAILURE)
      return
    }
    activeConnections.add(clientUdp)

    var upstreamRelay: Socks5UpstreamDialer.UdpRelaySession? = null
    var directUdp: DatagramSocket? = null
    try {
      if (dialer is Socks5UpstreamDialer) {
        upstreamRelay = try {
          dialer.openUdpRelay(15_000)
        } catch (e: IOException) {
          LogStore.w(TAG, "Upstream UDP ASSOCIATE failed: ${e.message}")
          sendReply(output, REP_GENERAL_FAILURE)
          return
        }
        activeConnections.add(upstreamRelay)
      } else {
        directUdp = DatagramSocket().apply {
          runCatching {
            sendBufferSize = 1024 * 1024
            receiveBufferSize = 1024 * 1024
          }
        }
        activeConnections.add(directUdp)
      }

      client.soTimeout = 0
      sendReply(output, REP_SUCCEEDED, clientUdp.localAddress, clientUdp.localPort)

      val lastClientPeer = AtomicReference<SocketAddress?>(null)
      val upstream = upstreamRelay
      val direct = directUdp

      val clientToTargetFuture = pool.submit {
        val buf = ByteArray(65_535)
        val pkt = DatagramPacket(buf, buf.size)
        try {
          while (running.get() && !clientUdp.isClosed) {
            pkt.length = buf.size
            clientUdp.receive(pkt)
            val len = pkt.length
            if (len < 10 || buf[2].toInt() != 0x00) continue
            lastClientPeer.set(pkt.socketAddress)
            if (upstream != null) {
              upstream.sendPacket(buf, len)
              onTraffic(0L, len.toLong())
            } else if (direct != null) {
              val parsed = parseSocksUdpRequest(buf, len) ?: continue
              val payloadLen = len - parsed.payloadOffset
              if (payloadLen <= 0) continue
              direct.send(
                DatagramPacket(
                  buf,
                  parsed.payloadOffset,
                  payloadLen,
                  parsed.targetAddress,
                  parsed.targetPort,
                )
              )
              onTraffic(0L, payloadLen.toLong())
            }
          }
        } catch (_: IOException) {
          // Closed
        }
      }

      val targetToClientFuture = pool.submit {
        val buf = ByteArray(65_535)
        val pkt = DatagramPacket(buf, buf.size)
        try {
          while (running.get() && !clientUdp.isClosed) {
            pkt.length = buf.size
            if (upstream != null) {
              upstream.receivePacket(pkt)
              val peer = lastClientPeer.get() ?: continue
              if (pkt.length > 0) {
                clientUdp.send(DatagramPacket(buf, pkt.length, peer))
                onTraffic(pkt.length.toLong(), 0L)
              }
            } else if (direct != null) {
              direct.receive(pkt)
              val peer = lastClientPeer.get() ?: continue
              val srcAddr = pkt.address ?: continue
              val header = buildSocksUdpHeader(srcAddr, pkt.port) ?: continue
              val framed = ByteArray(header.size + pkt.length)
              System.arraycopy(header, 0, framed, 0, header.size)
              System.arraycopy(buf, 0, framed, header.size, pkt.length)
              clientUdp.send(DatagramPacket(framed, framed.size, peer))
              onTraffic(pkt.length.toLong(), 0L)
            }
          }
        } catch (_: IOException) {
          // Closed
        }
      }

      // Keep UDP association alive until client closes the TCP control socket
      while (running.get()) {
        if (input.read() == -1) break
      }

      runCatching { clientUdp.close() }
      runCatching { upstream?.close() }
      runCatching { direct?.close() }
      runCatching { clientToTargetFuture.cancel(true) }
      runCatching { targetToClientFuture.cancel(true) }
    } finally {
      activeConnections.remove(clientUdp)
      runCatching { clientUdp.close() }
      if (upstreamRelay != null) {
        activeConnections.remove(upstreamRelay)
        runCatching { upstreamRelay.close() }
      }
      if (directUdp != null) {
        activeConnections.remove(directUdp)
        runCatching { directUdp.close() }
      }
    }
  }

  private data class ParsedSocksUdpPacket(
    val targetAddress: InetAddress,
    val targetPort: Int,
    val payloadOffset: Int,
  )

  private fun parseSocksUdpRequest(buf: ByteArray, len: Int): ParsedSocksUdpPacket? {
    if (len < 10) return null
    val atyp = buf[3].toInt() and 0xFF
    var pos = 4
    val addr: InetAddress = when (atyp) {
      ATYP_IPV4 -> {
        if (pos + 6 > len) return null
        val ipBytes = buf.copyOfRange(pos, pos + 4)
        pos += 4
        InetAddress.getByAddress(ipBytes)
      }
      ATYP_DOMAIN -> {
        if (pos + 1 > len) return null
        val dlen = buf[pos].toInt() and 0xFF
        pos += 1
        if (pos + dlen + 2 > len) return null
        val host = String(buf, pos, dlen, Charsets.US_ASCII)
        pos += dlen
        runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
      }
      ATYP_IPV6 -> {
        if (pos + 18 > len) return null
        val ipBytes = buf.copyOfRange(pos, pos + 16)
        pos += 16
        InetAddress.getByAddress(ipBytes)
      }
      else -> return null
    }
    val port = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
    pos += 2
    return ParsedSocksUdpPacket(addr, port, pos)
  }

  private fun buildSocksUdpHeader(addr: InetAddress, port: Int): ByteArray? {
    return when (addr) {
      is Inet4Address -> {
        val out = ByteArray(10)
        out[3] = ATYP_IPV4.toByte()
        System.arraycopy(addr.address, 0, out, 4, 4)
        out[8] = ((port ushr 8) and 0xFF).toByte()
        out[9] = (port and 0xFF).toByte()
        out
      }
      is Inet6Address -> {
        val out = ByteArray(22)
        out[3] = ATYP_IPV6.toByte()
        System.arraycopy(addr.address, 0, out, 4, 16)
        out[20] = ((port ushr 8) and 0xFF).toByte()
        out[21] = (port and 0xFF).toByte()
        out
      }
      else -> null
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

  private fun sendReply(
    output: OutputStream,
    rep: Int,
    bindAddr: InetAddress? = null,
    bindPort: Int = 0,
  ) {
    val reply = when (bindAddr) {
      is Inet4Address -> {
        val out = ByteArray(10)
        out[0] = SOCKS_VERSION.toByte()
        out[1] = rep.toByte()
        out[3] = ATYP_IPV4.toByte()
        System.arraycopy(bindAddr.address, 0, out, 4, 4)
        out[8] = ((bindPort ushr 8) and 0xFF).toByte()
        out[9] = (bindPort and 0xFF).toByte()
        out
      }
      is Inet6Address -> {
        val out = ByteArray(22)
        out[0] = SOCKS_VERSION.toByte()
        out[1] = rep.toByte()
        out[3] = ATYP_IPV6.toByte()
        System.arraycopy(bindAddr.address, 0, out, 4, 16)
        out[20] = ((bindPort ushr 8) and 0xFF).toByte()
        out[21] = (bindPort and 0xFF).toByte()
        out
      }
      else -> byteArrayOf(
        SOCKS_VERSION.toByte(),
        rep.toByte(),
        0x00,
        ATYP_IPV4.toByte(),
        0, 0, 0, 0,
        0, 0,
      )
    }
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
    private const val CMD_UDP_ASSOCIATE = 0x03
    private const val ATYP_IPV4 = 0x01
    private const val ATYP_DOMAIN = 0x03
    private const val ATYP_IPV6 = 0x04
    private const val REP_SUCCEEDED = 0x00
    private const val REP_GENERAL_FAILURE = 0x01
    private const val REP_CONNECTION_REFUSED = 0x05
    private const val REP_COMMAND_NOT_SUPPORTED = 0x07
    private const val REP_ADDRESS_TYPE_NOT_SUPPORTED = 0x08
  }
}

class Socks5UpstreamDialer(
  private val proxyHost: String,
  private val proxyPort: Int,
) : TunnelDialer {
  class UdpRelaySession(
    private val controlSocket: Socket,
    private val relaySocket: DatagramSocket,
  ) : Closeable {
    fun sendPacket(data: ByteArray, length: Int) {
      relaySocket.send(DatagramPacket(data, length))
    }

    fun receivePacket(packet: DatagramPacket) {
      relaySocket.receive(packet)
    }

    override fun close() {
      runCatching { relaySocket.close() }
      runCatching { controlSocket.close() }
    }
  }

  fun openUdpRelay(timeoutMs: Int = 15_000): UdpRelaySession {
    val sock = Socket()
    val udpSock = DatagramSocket()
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

      // CMD_UDP_ASSOCIATE (0x03) with 0.0.0.0:0
      out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
      out.flush()

      val header = ByteArray(4)
      inp.readFully(header)
      if (header[1].toInt() != 0x00) {
        throw IOException("Upstream SOCKS5 UDP ASSOCIATE failed (${header[1].toInt() and 0xFF})")
      }
      val atyp = header[3].toInt() and 0xFF
      val rawAddr: InetAddress = when (atyp) {
        0x01 -> {
          val b = ByteArray(4)
          inp.readFully(b)
          InetAddress.getByAddress(b)
        }
        0x04 -> {
          val b = ByteArray(16)
          inp.readFully(b)
          InetAddress.getByAddress(b)
        }
        0x03 -> {
          val dlen = inp.readUnsignedByte()
          val b = ByteArray(dlen)
          inp.readFully(b)
          InetAddress.getByName(String(b, Charsets.US_ASCII))
        }
        else -> throw IOException("Unsupported upstream SOCKS5 ATYP $atyp")
      }
      val relayPort = inp.readUnsignedShort()
      val relayAddr = if (rawAddr.isAnyLocalAddress) InetAddress.getByName(proxyHost) else rawAddr

      sock.soTimeout = 0
      udpSock.run {
        runCatching {
          sendBufferSize = 1024 * 1024
          receiveBufferSize = 1024 * 1024
        }
        connect(relayAddr, relayPort)
      }
      return UdpRelaySession(sock, udpSock)
    } catch (e: Exception) {
      runCatching { udpSock.close() }
      runCatching { sock.close() }
      if (e is IOException) throw e
      throw IOException("Upstream SOCKS5 UDP ASSOCIATE error: ${e.message}", e)
    }
  }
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
