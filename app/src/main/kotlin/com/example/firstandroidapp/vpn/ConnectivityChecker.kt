package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.LogStore
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class ConnectionCheckResult(
  val success: Boolean,
  val latencyMs: Long,
  val statusCode: Int = 0,
  val message: String,
)

object ConnectivityChecker {
  private const val TAG = "ConnCheck"

  fun checkViaSocks5(
    proxyHost: String,
    proxyPort: Int,
    urlString: String,
    username: String = "",
    password: String = "",
    timeoutMs: Int = 12_000,
  ): ConnectionCheckResult {
    val dialHost = if (proxyHost == "0.0.0.0" || proxyHost == "::") "127.0.0.1" else proxyHost
    val startNs = System.nanoTime()
    return try {
      val uri = URI(urlString.trim())
      val scheme = uri.scheme?.lowercase() ?: "https"
      val host = uri.host ?: throw IllegalArgumentException("Invalid URL: $urlString")
      val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
      val path = buildString {
        append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
        if (!uri.rawQuery.isNullOrEmpty()) {
          append('?').append(uri.rawQuery)
        }
      }

      val rawSocket = openSocks5Socket(
        proxyHost = dialHost,
        proxyPort = proxyPort,
        targetHost = host,
        targetPort = port,
        username = username,
        password = password,
        timeoutMs = timeoutMs,
      )

      val activeSocket: Socket = if (scheme == "https") {
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        (sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket).apply {
          soTimeout = timeoutMs
          startHandshake()
        }
      } else {
        rawSocket
      }

      activeSocket.use { sock ->
        val out = sock.getOutputStream()
        val req = "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: SocksGate/1.0\r\nConnection: close\r\n\r\n"
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()

        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
        val statusLine = reader.readLine() ?: throw IllegalStateException("Empty HTTP response")
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

        val ok = statusCode in 200..399
        val msg = if (ok) {
          "HTTP $statusCode • ${elapsedMs}ms"
        } else {
          "HTTP $statusCode ($statusLine)"
        }
        LogStore.i(TAG, "Check $urlString via $dialHost:$proxyPort -> $msg")
        ConnectionCheckResult(
          success = ok,
          latencyMs = elapsedMs,
          statusCode = statusCode,
          message = msg,
        )
      }
    } catch (e: Exception) {
      val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
      val errMsg = e.message ?: e::class.java.simpleName
      LogStore.e(TAG, "Check $urlString via $dialHost:$proxyPort failed (${elapsedMs}ms): $errMsg")
      ConnectionCheckResult(
        success = false,
        latencyMs = elapsedMs,
        statusCode = 0,
        message = "Failed: $errMsg",
      )
    }
  }

  private fun openSocks5Socket(
    proxyHost: String,
    proxyPort: Int,
    targetHost: String,
    targetPort: Int,
    username: String,
    password: String,
    timeoutMs: Int,
  ): Socket {
    val sock = Socket()
    try {
      sock.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
      sock.soTimeout = timeoutMs
      val out = sock.getOutputStream()
      val inp = DataInputStream(sock.getInputStream())

      val useAuth = username.isNotEmpty() || password.isNotEmpty()
      if (useAuth) {
        out.write(byteArrayOf(0x05, 0x01, 0x02))
        out.flush()
        val methodResp = ByteArray(2)
        inp.readFully(methodResp)
        if (methodResp[0].toInt() != 0x05 || methodResp[1].toInt() != 0x02) {
          throw IOException("SOCKS5 proxy rejected username/password auth")
        }
        val uBytes = username.toByteArray(Charsets.UTF_8)
        val pBytes = password.toByteArray(Charsets.UTF_8)
        val authReq = ByteArray(3 + uBytes.size + pBytes.size)
        authReq[0] = 0x01
        authReq[1] = uBytes.size.toByte()
        System.arraycopy(uBytes, 0, authReq, 2, uBytes.size)
        authReq[2 + uBytes.size] = pBytes.size.toByte()
        System.arraycopy(pBytes, 0, authReq, 3 + uBytes.size, pBytes.size)
        out.write(authReq)
        out.flush()
        val authResp = ByteArray(2)
        inp.readFully(authResp)
        if (authResp[0].toInt() != 0x01 || authResp[1].toInt() != 0x00) {
          throw IOException("SOCKS5 authentication failed")
        }
      } else {
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val methodResp = ByteArray(2)
        inp.readFully(methodResp)
        if (methodResp[0].toInt() != 0x05 || methodResp[1].toInt() != 0x00) {
          throw IOException("SOCKS5 proxy rejected no-auth greeting")
        }
      }

      val domain = targetHost.toByteArray(Charsets.UTF_8)
      val req = ByteArray(4 + 1 + domain.size + 2)
      req[0] = 0x05
      req[1] = 0x01
      req[2] = 0x00
      req[3] = 0x03
      req[4] = domain.size.toByte()
      System.arraycopy(domain, 0, req, 5, domain.size)
      req[5 + domain.size] = ((targetPort ushr 8) and 0xFF).toByte()
      req[6 + domain.size] = (targetPort and 0xFF).toByte()
      out.write(req)
      out.flush()

      val header = ByteArray(4)
      inp.readFully(header)
      val rep = header[1].toInt() and 0xFF
      if (rep != 0x00) {
        throw IOException("SOCKS5 CONNECT failed (code $rep)")
      }
      when (header[3].toInt() and 0xFF) {
        0x01 -> inp.readFully(ByteArray(6))
        0x03 -> {
          val dlen = inp.readUnsignedByte()
          inp.readFully(ByteArray(dlen + 2))
        }
        0x04 -> inp.readFully(ByteArray(18))
      }
      return sock
    } catch (e: Exception) {
      runCatching { sock.close() }
      if (e is IOException) throw e
      throw IOException("SOCKS5 connect error: ${e.message}", e)
    }
  }
}
