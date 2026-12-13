package com.socksgate.vpn

import com.socksgate.data.ProxySettings
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class Socks5ProxyServerTest {
  @Test
  fun relaysDataOverIpv4AndDomainConnect() {
    val echoServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    val echoExecutor = Executors.newCachedThreadPool()
    val echoThread = Thread {
      while (!echoServer.isClosed) {
        try {
          val sock = echoServer.accept()
          echoExecutor.execute {
            sock.use { s ->
              val buf = ByteArray(1024)
              val inp = s.getInputStream()
              val out = s.getOutputStream()
              while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                out.flush()
              }
            }
          }
        } catch (_: Exception) {
          break
        }
      }
    }.apply { isDaemon = true; start() }

    val proxy = Socks5ProxyServer(
      listenAddress = "127.0.0.1",
      listenPort = 0,
      onTraffic = { _, _ -> },
      onConnOpened = {},
      onConnClosed = {},
    )
    proxy.start()

    try {
      // 1. Test IPv4 CONNECT
      Socket("127.0.0.1", proxy.boundPort).use { client ->
        val out = client.getOutputStream()
        val inp = DataInputStream(client.getInputStream())

        // Greeting: VER=5, NMETHODS=1, METHOD=0 (NO_AUTH)
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val methodReply = ByteArray(2)
        inp.readFully(methodReply)
        assertArrayEquals(byteArrayOf(0x05, 0x00), methodReply)

        // CONNECT 127.0.0.1:<echoPort>
        val port = echoServer.localPort
        out.write(
          byteArrayOf(
            0x05, 0x01, 0x00, 0x01,
            127, 0, 0, 1,
            ((port ushr 8) and 0xFF).toByte(),
            (port and 0xFF).toByte(),
          )
        )
        out.flush()

        val resp = ByteArray(10)
        inp.readFully(resp)
        assertEquals(0x05, resp[0].toInt() and 0xFF)
        assertEquals(0x00, resp[1].toInt() and 0xFF)

        val payload = "hello-socks5-ipv4".toByteArray()
        out.write(payload)
        out.flush()
        val echoed = ByteArray(payload.size)
        inp.readFully(echoed)
        assertArrayEquals(payload, echoed)
      }

      // 2. Test DOMAIN CONNECT (localhost)
      Socket("127.0.0.1", proxy.boundPort).use { client ->
        val out = client.getOutputStream()
        val inp = DataInputStream(client.getInputStream())

        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val methodReply = ByteArray(2)
        inp.readFully(methodReply)
        assertArrayEquals(byteArrayOf(0x05, 0x00), methodReply)

        val domain = "localhost".toByteArray(Charsets.US_ASCII)
        val port = echoServer.localPort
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

        val resp = ByteArray(10)
        inp.readFully(resp)
        assertEquals(0x00, resp[1].toInt() and 0xFF)

        val payload = "hello-socks5-domain".toByteArray()
        out.write(payload)
        out.flush()
        val echoed = ByteArray(payload.size)
        inp.readFully(echoed)
        assertArrayEquals(payload, echoed)
      }
    } finally {
      proxy.stop()
      echoServer.close()
      echoExecutor.shutdownNow()
      echoThread.interrupt()
    }
  }

  @Test
  fun defaultProxyPortIs10810() {
    assertEquals(10810, ProxySettings().listenPort)
  }

  @Test
  fun enforcesUsernamePasswordAuthentication() {
    val echoServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    val echoExecutor = Executors.newCachedThreadPool()
    val echoThread = Thread {
      while (!echoServer.isClosed) {
        try {
          val sock = echoServer.accept()
          echoExecutor.execute {
            sock.use { s ->
              val buf = ByteArray(1024)
              val inp = s.getInputStream()
              val out = s.getOutputStream()
              while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                out.flush()
              }
            }
          }
        } catch (_: Exception) {
          break
        }
      }
    }.apply { isDaemon = true; start() }

    val proxy = Socks5ProxyServer(
      listenAddress = "127.0.0.1",
      listenPort = 0,
      authUsername = "alice",
      authPassword = "secret",
      onTraffic = { _, _ -> },
      onConnOpened = {},
      onConnClosed = {},
    )
    proxy.start()

    try {
      // 1. Rejects NO_AUTH when credentials are configured
      Socket("127.0.0.1", proxy.boundPort).use { client ->
        val out = client.getOutputStream()
        val inp = DataInputStream(client.getInputStream())
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val methodReply = ByteArray(2)
        inp.readFully(methodReply)
        assertArrayEquals(byteArrayOf(0x05, 0xFF.toByte()), methodReply)
      }

      // 2. Rejects wrong password
      Socket("127.0.0.1", proxy.boundPort).use { client ->
        val out = client.getOutputStream()
        val inp = DataInputStream(client.getInputStream())
        out.write(byteArrayOf(0x05, 0x01, 0x02))
        out.flush()
        val methodReply = ByteArray(2)
        inp.readFully(methodReply)
        assertArrayEquals(byteArrayOf(0x05, 0x02), methodReply)

        val u = "alice".toByteArray()
        val p = "wrong".toByteArray()
        out.write(byteArrayOf(0x01, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
        out.flush()
        val authReply = ByteArray(2)
        inp.readFully(authReply)
        assertArrayEquals(byteArrayOf(0x01, 0x01), authReply)
      }

      // 3. Accepts valid username/password and relays traffic
      Socket("127.0.0.1", proxy.boundPort).use { client ->
        val out = client.getOutputStream()
        val inp = DataInputStream(client.getInputStream())
        out.write(byteArrayOf(0x05, 0x01, 0x02))
        out.flush()
        val methodReply = ByteArray(2)
        inp.readFully(methodReply)
        assertArrayEquals(byteArrayOf(0x05, 0x02), methodReply)

        val u = "alice".toByteArray()
        val p = "secret".toByteArray()
        out.write(byteArrayOf(0x01, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
        out.flush()
        val authReply = ByteArray(2)
        inp.readFully(authReply)
        assertArrayEquals(byteArrayOf(0x01, 0x00), authReply)

        val port = echoServer.localPort
        out.write(
          byteArrayOf(
            0x05, 0x01, 0x00, 0x01,
            127, 0, 0, 1,
            ((port ushr 8) and 0xFF).toByte(),
            (port and 0xFF).toByte(),
          )
        )
        out.flush()

        val resp = ByteArray(10)
        inp.readFully(resp)
        assertEquals(0x00, resp[1].toInt() and 0xFF)

        val payload = "hello-auth-socks5".toByteArray()
        out.write(payload)
        out.flush()
        val echoed = ByteArray(payload.size)
        inp.readFully(echoed)
        assertArrayEquals(payload, echoed)
      }
    } finally {
      proxy.stop()
      echoServer.close()
      echoExecutor.shutdownNow()
      echoThread.interrupt()
    }
  }

  @Test
  fun relaysUdpAssociateDirectAndChainedWithAuth() {
    val udpEcho = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
    val echoThread = Thread {
      val buf = ByteArray(2048)
      val pkt = DatagramPacket(buf, buf.size)
      while (!udpEcho.isClosed) {
        try {
          pkt.length = buf.size
          udpEcho.receive(pkt)
          udpEcho.send(DatagramPacket(pkt.data, pkt.length, pkt.socketAddress))
        } catch (_: Exception) {
          break
        }
      }
    }.apply { isDaemon = true; start() }

    val backendProxy = Socks5ProxyServer(
      listenAddress = "127.0.0.1",
      listenPort = 0,
      onTraffic = { _, _ -> },
      onConnOpened = {},
      onConnClosed = {},
    )
    backendProxy.start()

    val frontendProxy = Socks5ProxyServer(
      listenAddress = "127.0.0.1",
      listenPort = 0,
      dialer = Socks5UpstreamDialer("127.0.0.1", backendProxy.boundPort),
      authUsername = "alice",
      authPassword = "secret",
      onTraffic = { _, _ -> },
      onConnOpened = {},
      onConnClosed = {},
    )
    frontendProxy.start()

    try {
      Socket("127.0.0.1", frontendProxy.boundPort).use { ctrl ->
        val out = ctrl.getOutputStream()
        val inp = DataInputStream(ctrl.getInputStream())

        // Authenticate
        out.write(byteArrayOf(0x05, 0x01, 0x02))
        out.flush()
        val m = ByteArray(2)
        inp.readFully(m)
        assertArrayEquals(byteArrayOf(0x05, 0x02), m)

        val u = "alice".toByteArray()
        val p = "secret".toByteArray()
        out.write(byteArrayOf(0x01, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
        out.flush()
        val ar = ByteArray(2)
        inp.readFully(ar)
        assertArrayEquals(byteArrayOf(0x01, 0x00), ar)

        // UDP ASSOCIATE
        out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()
        val resp = ByteArray(10)
        inp.readFully(resp)
        assertEquals(0x00, resp[1].toInt() and 0xFF)
        val relayIp = InetAddress.getByAddress(resp.copyOfRange(4, 8))
        val relayPort = ((resp[8].toInt() and 0xFF) shl 8) or (resp[9].toInt() and 0xFF)

        DatagramSocket().use { clientUdp ->
          clientUdp.soTimeout = 3000
          val payload = "hello-udp-chained-quic".toByteArray()
          val echoPort = udpEcho.localPort
          val pkt = byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            127, 0, 0, 1,
            ((echoPort ushr 8) and 0xFF).toByte(),
            (echoPort and 0xFF).toByte(),
          ) + payload
          clientUdp.send(DatagramPacket(pkt, pkt.size, relayIp, relayPort))

          val recvBuf = ByteArray(2048)
          val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
          clientUdp.receive(recvPkt)
          assertEquals(10 + payload.size, recvPkt.length)
          assertArrayEquals(payload, recvBuf.copyOfRange(10, recvPkt.length))
        }
      }
    } finally {
      frontendProxy.stop()
      backendProxy.stop()
      udpEcho.close()
      echoThread.interrupt()
    }
  }
}
