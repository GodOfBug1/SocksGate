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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class Socks5ProxyServer(
  private val listenAddress: String,
  private val listenPort: Int,
  private val dialer: TunnelDialer = DirectTcpDialer,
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

      if (!methods.contains(AUTH_NONE.toByte())) {
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NO_ACCEPTABLE.toByte()))
        output.flush()
        return
      }
      output.write(byteArrayOf(SOCKS_VERSION.toByte(), AUTH_NONE.toByte()))
      output.flush()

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
    private const val AUTH_NO_ACCEPTABLE = 0xFF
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
