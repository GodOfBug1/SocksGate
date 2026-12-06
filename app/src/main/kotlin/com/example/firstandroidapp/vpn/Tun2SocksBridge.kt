package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.LogStore
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Tun2SocksBridge(
  private val tunIn: InputStream,
  private val tunOut: OutputStream,
  private val socksHost: String,
  private val socksPort: Int,
  private val mtu: Int = 1400,
  private val socksUsername: String = "",
  private val socksPassword: String = "",
) {
  private val running = AtomicBoolean(false)
  private val random = SecureRandom()
  private val ipIdGen = AtomicInteger(1)
  private val writeLock = Any()
  private val sessions = ConcurrentHashMap<FlowKey, TcpRelaySession>()
  private var executor: ExecutorService? = null

  fun runBlocking() {
    if (!running.compareAndSet(false, true)) return
    val pool = Executors.newCachedThreadPool()
    executor = pool
    val buf = ByteArray(32 * 1024)

    try {
      while (running.get()) {
        val len = try {
          tunIn.read(buf)
        } catch (_: Exception) {
          break
        }
        if (len == 0) {
          try {
            Thread.sleep(10)
          } catch (_: InterruptedException) {
            break
          }
          continue
        }
        if (len < 0) break
        if (len < 20) continue
        val pkt = buf.copyOfRange(0, len)
        handleTunPacket(pkt, pool)
      }
    } finally {
      stop()
    }
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    for (session in sessions.values) {
      runCatching { session.close() }
    }
    sessions.clear()
    executor?.shutdownNow()
    executor = null
  }

  private fun handleTunPacket(raw: ByteArray, pool: ExecutorService) {
    val version = (raw[0].toInt() and 0xF0) ushr 4
    if (version != 4) return
    val ihl = (raw[0].toInt() and 0x0F) * 4
    if (ihl < 20 || raw.size < ihl) return
    val totalLen = ((raw[2].toInt() and 0xFF) shl 8) or (raw[3].toInt() and 0xFF)
    val endIdx = totalLen.coerceAtMost(raw.size)
    if (endIdx < ihl) return

    val proto = raw[9].toInt() and 0xFF
    val srcIp = raw.copyOfRange(12, 16)
    val dstIp = raw.copyOfRange(16, 20)

    when (proto) {
      UserspaceNetStack.PROTO_UDP -> {
        if (endIdx - ihl < 8) return
        val srcPort = ((raw[ihl].toInt() and 0xFF) shl 8) or (raw[ihl + 1].toInt() and 0xFF)
        val dstPort = ((raw[ihl + 2].toInt() and 0xFF) shl 8) or (raw[ihl + 3].toInt() and 0xFF)
        if (dstPort == 53 && endIdx > ihl + 8) {
          val dnsQuery = raw.copyOfRange(ihl + 8, endIdx)
          pool.execute { forwardDnsOverSocks(srcIp, dstIp, srcPort, dstPort, dnsQuery) }
        }
      }
      UserspaceNetStack.PROTO_TCP -> {
        if (endIdx - ihl < 20) return
        val srcPort = ((raw[ihl].toInt() and 0xFF) shl 8) or (raw[ihl + 1].toInt() and 0xFF)
        val dstPort = ((raw[ihl + 2].toInt() and 0xFF) shl 8) or (raw[ihl + 3].toInt() and 0xFF)
        val seq = UserspaceNetStack.readUint32(raw, ihl + 4)
        val ack = UserspaceNetStack.readUint32(raw, ihl + 8)
        val dataOff = ((raw[ihl + 12].toInt() and 0xF0) ushr 4) * 4
        if (dataOff < 20 || ihl + dataOff > endIdx) return
        val flags = raw[ihl + 13].toInt() and 0xFF
        val payload = if (ihl + dataOff < endIdx) raw.copyOfRange(ihl + dataOff, endIdx) else ByteArray(0)

        val key = FlowKey(
          srcIpInt = UserspaceNetStack.bytesToInt(srcIp),
          srcPort = srcPort,
          dstIpInt = UserspaceNetStack.bytesToInt(dstIp),
          dstPort = dstPort,
        )

        if ((flags and FLAG_SYN) != 0 && (flags and FLAG_ACK) == 0) {
          sessions.remove(key)?.close()
          val session = TcpRelaySession(key, srcIp, srcPort, dstIp, dstPort, seq)
          sessions[key] = session
          pool.execute { session.start() }
          return
        }

        val session = sessions[key] ?: return
        session.onTunTcp(seq, ack, flags, payload)
      }
    }
  }

  private fun forwardDnsOverSocks(
    srcIp: ByteArray,
    dstIp: ByteArray,
    srcPort: Int,
    dstPort: Int,
    dnsQuery: ByteArray,
  ) {
    try {
      openSocks5Tcp("1.1.1.1", 53, 8_000).use { sock ->
        sock.soTimeout = 8_000
        val dos = DataOutputStream(sock.getOutputStream())
        dos.writeShort(dnsQuery.size)
        dos.write(dnsQuery)
        dos.flush()

        val dis = DataInputStream(sock.getInputStream())
        val respLen = dis.readUnsignedShort()
        val resp = ByteArray(respLen)
        dis.readFully(resp)

        val udp = UserspaceNetStack.buildUdpSegment(dstIp, srcIp, dstPort, srcPort, resp)
        val ipPkt = UserspaceNetStack.buildIpv4Packet(dstIp, srcIp, UserspaceNetStack.PROTO_UDP, udp, ipIdGen.getAndIncrement())
        writeToTun(ipPkt)
      }
    } catch (_: Exception) {
      // Drop failed DNS query
    }
  }

  private fun openSocks5Tcp(host: String, port: Int, timeoutMs: Int): Socket {
    val sock = Socket()
    sock.connect(InetSocketAddress(socksHost, socksPort), timeoutMs)
    sock.soTimeout = timeoutMs
    val out = sock.getOutputStream()
    val inp = DataInputStream(sock.getInputStream())

    val useAuth = socksUsername.isNotEmpty() || socksPassword.isNotEmpty()
    if (useAuth) {
      out.write(byteArrayOf(0x05, 0x01, 0x02))
      out.flush()
      val methodResp = ByteArray(2)
      inp.readFully(methodResp)
      if (methodResp[0].toInt() != 0x05 || methodResp[1].toInt() != 0x02) {
        sock.close()
        throw IllegalStateException("SOCKS5 user/pass method rejected")
      }
      val uBytes = socksUsername.toByteArray(Charsets.UTF_8)
      val pBytes = socksPassword.toByteArray(Charsets.UTF_8)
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
        sock.close()
        throw IllegalStateException("SOCKS5 authentication rejected")
      }
    } else {
      out.write(byteArrayOf(0x05, 0x01, 0x00))
      out.flush()
      val methodResp = ByteArray(2)
      inp.readFully(methodResp)
      if (methodResp[0].toInt() != 0x05 || methodResp[1].toInt() != 0x00) {
        sock.close()
        throw IllegalStateException("SOCKS5 greeting rejected")
      }
    }

    val ipBytes = InetAddress.getByName(host).address
    val req = ByteArray(10)
    req[0] = 0x05
    req[1] = 0x01
    req[2] = 0x00
    req[3] = 0x01
    System.arraycopy(ipBytes, 0, req, 4, 4)
    req[8] = ((port ushr 8) and 0xFF).toByte()
    req[9] = (port and 0xFF).toByte()
    out.write(req)
    out.flush()

    val header = ByteArray(4)
    inp.readFully(header)
    if (header[1].toInt() != 0x00) {
      sock.close()
      throw IllegalStateException("SOCKS5 CONNECT failed (${header[1].toInt() and 0xFF})")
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
    return sock
  }

  private fun writeToTun(ipPacket: ByteArray) {
    synchronized(writeLock) {
      runCatching {
        tunOut.write(ipPacket)
        tunOut.flush()
      }
    }
  }

  private fun sendTcpToTun(
    srcIp: ByteArray,
    srcPort: Int,
    dstIp: ByteArray,
    dstPort: Int,
    seq: Long,
    ack: Long,
    flags: Int,
    payload: ByteArray,
  ) {
    val tcp = ByteArray(20 + payload.size)
    val bb = ByteBuffer.wrap(tcp)
    bb.putShort(srcPort.toShort())
    bb.putShort(dstPort.toShort())
    bb.putInt(seq.toInt())
    bb.putInt(ack.toInt())
    bb.put((5 shl 4).toByte())
    bb.put(flags.toByte())
    bb.putShort(65535.toShort())
    bb.putShort(0)
    bb.putShort(0)
    if (payload.isNotEmpty()) bb.put(payload)
    val csum = UserspaceNetStack.transportChecksum(srcIp, dstIp, UserspaceNetStack.PROTO_TCP, tcp)
    tcp[16] = ((csum ushr 8) and 0xFF).toByte()
    tcp[17] = (csum and 0xFF).toByte()
    val ipPkt = UserspaceNetStack.buildIpv4Packet(srcIp, dstIp, UserspaceNetStack.PROTO_TCP, tcp, ipIdGen.getAndIncrement())
    writeToTun(ipPkt)
  }

  private inner class TcpRelaySession(
    private val key: FlowKey,
    private val clientIp: ByteArray,
    private val clientPort: Int,
    private val targetIp: ByteArray,
    private val targetPort: Int,
    clientIsn: Long,
  ) {
    private val lock = Object()
    private var sock: Socket? = null
    private var closed = false
    private var serverSeq: Long = (random.nextInt() and 0x7FFFFFFF).toLong() + 1000L
    private var clientNextSeq: Long = (clientIsn + 1L) and 0xFFFFFFFFL
    private val maxChunk = (mtu - 40).coerceIn(536, 1360)

    fun start() {
      try {
        val targetHost = InetAddress.getByAddress(targetIp).hostAddress!!
        val s = openSocks5Tcp(targetHost, targetPort, 10_000)
        synchronized(lock) {
          if (closed) {
            runCatching { s.close() }
            return
          }
          sock = s
        }
        sendTcpToTun(targetIp, targetPort, clientIp, clientPort, serverSeq, clientNextSeq, FLAG_SYN or FLAG_ACK, ByteArray(0))
        serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL

        val inp = s.getInputStream()
        val buf = ByteArray(maxChunk)
        while (running.get() && !closed) {
          val n = inp.read(buf)
          if (n <= 0) break
          var offset = 0
          while (offset < n) {
            val chunkLen = minOf(maxChunk, n - offset)
            val chunk = buf.copyOfRange(offset, offset + chunkLen)
            val seqNow: Long
            val ackNow: Long
            synchronized(lock) {
              seqNow = serverSeq
              ackNow = clientNextSeq
              serverSeq = (serverSeq + chunk.size.toLong()) and 0xFFFFFFFFL
            }
            sendTcpToTun(targetIp, targetPort, clientIp, clientPort, seqNow, ackNow, FLAG_ACK or FLAG_PSH, chunk)
            offset += chunkLen
          }
        }
        if (!closed) {
          val seqNow: Long
          val ackNow: Long
          synchronized(lock) {
            seqNow = serverSeq
            ackNow = clientNextSeq
            serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
          }
          sendTcpToTun(targetIp, targetPort, clientIp, clientPort, seqNow, ackNow, FLAG_FIN or FLAG_ACK, ByteArray(0))
        }
      } catch (_: Exception) {
        sendTcpToTun(targetIp, targetPort, clientIp, clientPort, serverSeq, clientNextSeq, FLAG_RST or FLAG_ACK, ByteArray(0))
      } finally {
        close()
      }
    }

    fun onTunTcp(seq: Long, @Suppress("UNUSED_PARAMETER") ack: Long, flags: Int, payload: ByteArray) {
      if ((flags and FLAG_RST) != 0) {
        close()
        return
      }
      if (payload.isNotEmpty()) {
        val expected = synchronized(lock) { seq == clientNextSeq }
        if (expected) {
          val s = sock
          if (s != null) {
            runCatching {
              s.getOutputStream().write(payload)
              s.getOutputStream().flush()
            }.onFailure {
              close()
              return
            }
          }
          val seqNow: Long
          val ackNow: Long
          synchronized(lock) {
            clientNextSeq = (clientNextSeq + payload.size.toLong()) and 0xFFFFFFFFL
            seqNow = serverSeq
            ackNow = clientNextSeq
          }
          sendTcpToTun(targetIp, targetPort, clientIp, clientPort, seqNow, ackNow, FLAG_ACK, ByteArray(0))
        }
      }
      if ((flags and FLAG_FIN) != 0) {
        val seqNow: Long
        val ackNow: Long
        synchronized(lock) {
          clientNextSeq = (clientNextSeq + 1L) and 0xFFFFFFFFL
          seqNow = serverSeq
          ackNow = clientNextSeq
        }
        sendTcpToTun(targetIp, targetPort, clientIp, clientPort, seqNow, ackNow, FLAG_ACK, ByteArray(0))
        runCatching { sock?.shutdownOutput() }
      }
    }

    fun close() {
      synchronized(lock) {
        if (closed) return
        closed = true
      }
      runCatching { sock?.close() }
      sock = null
      sessions.remove(key)
    }
  }

  private data class FlowKey(
    val srcIpInt: Int,
    val srcPort: Int,
    val dstIpInt: Int,
    val dstPort: Int,
  )

  companion object {
    private const val FLAG_FIN = 0x01
    private const val FLAG_SYN = 0x02
    private const val FLAG_RST = 0x04
    private const val FLAG_PSH = 0x08
    private const val FLAG_ACK = 0x10
  }
}
