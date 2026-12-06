package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.LogStore
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Proxy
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

      val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(dialHost, proxyPort))
      val rawSocket = Socket(proxy)
      rawSocket.soTimeout = timeoutMs
      rawSocket.connect(InetSocketAddress.createUnresolved(host, port), timeoutMs)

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
        val req = "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: OpenVPN-SOCKS5/1.0\r\nConnection: close\r\n\r\n"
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
}
