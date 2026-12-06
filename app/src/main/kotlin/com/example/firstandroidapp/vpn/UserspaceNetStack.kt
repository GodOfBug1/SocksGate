package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.LogStore
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

interface TunnelConnection : Closeable {
  val inputStream: InputStream
  val outputStream: OutputStream
}

interface TunnelDialer {
  fun connect(host: String, port: Int, timeoutMs: Int): TunnelConnection
}

object DirectTcpDialer : TunnelDialer {
  override fun connect(host: String, port: Int, timeoutMs: Int): TunnelConnection {
    val socket = Socket()
    socket.connect(InetSocketAddress(host, port), timeoutMs)
    return object : TunnelConnection {
      override val inputStream: InputStream = socket.getInputStream()
      override val outputStream: OutputStream = socket.getOutputStream()
      override fun close() = socket.close()
    }
  }
}

class UserspaceNetStack(
  localIp: String,
  dnsServers: List<String>,
  mtu: Int = 1400,
  private val sendIpPacket: (ByteArray) -> Unit,
) : TunnelDialer {
  private val localIpBytes: ByteArray = InetAddress.getByName(localIp).address.also {
    require(it.size == 4) { "Only IPv4 tunnel address supported: $localIp" }
  }
  private val localIpInt: Int = bytesToInt(localIpBytes)
  private val dnsIpList: List<ByteArray> = dnsServers
    .mapNotNull { runCatching { InetAddress.getByName(it).address }.getOrNull() }
    .filter { it.size == 4 }
    .ifEmpty { listOf(byteArrayOf(1, 1, 1, 1), byteArrayOf(8, 8, 8, 8)) }

  private val mss: Int = (mtu - 40).coerceIn(536, 1360)
  private val running = AtomicBoolean(true)
  private val random = SecureRandom()
  private val ipIdCounter = AtomicInteger(1)
  private val nextEphemeralPort = AtomicInteger(40000 + random.nextInt(10000))
  private val dnsTxIdCounter = AtomicInteger(1 + random.nextInt(30000))

  private val tcpConnections = ConcurrentHashMap<TcpKey, UserspaceTcpConnection>()
  private val pendingDns = ConcurrentHashMap<Int, CompletableFuture<ByteArray>>()
  private val dnsCache = ConcurrentHashMap<String, CachedDnsEntry>()

  private val retransmitExecutor = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "UserspaceNetStack-Retx").apply { isDaemon = true }
  }

  init {
    retransmitExecutor.scheduleWithFixedDelay(
      { runCatching { tickRetransmits() } },
      200L,
      200L,
      TimeUnit.MILLISECONDS,
    )
  }

  override fun connect(host: String, port: Int, timeoutMs: Int): TunnelConnection {
    if (!running.get()) throw IOException("Userspace network stack is stopped")
    val remoteIpBytes = resolveHost(host)
    val remoteIpInt = bytesToInt(remoteIpBytes)
    val localPort = allocateLocalPort(remoteIpInt, port)
    val key = TcpKey(remoteIpInt, port, localPort)
    val conn = UserspaceTcpConnection(key, remoteIpBytes)
    tcpConnections[key] = conn
    return try {
      conn.connect(timeoutMs)
      conn
    } catch (e: Exception) {
      tcpConnections.remove(key)
      runCatching { conn.forceClose() }
      throw e
    }
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    retransmitExecutor.shutdownNow()
    for (future in pendingDns.values) {
      future.cancel(true)
    }
    pendingDns.clear()
    for (conn in tcpConnections.values) {
      runCatching { conn.forceClose() }
    }
    tcpConnections.clear()
  }

  fun onInboundIpPacket(raw: ByteArray) {
    if (!running.get() || raw.size < 20) return
    val version = (raw[0].toInt() and 0xF0) ushr 4
    if (version != 4) return
    val ihl = (raw[0].toInt() and 0x0F) * 4
    if (ihl < 20 || raw.size < ihl) return
    val totalLen = ((raw[2].toInt() and 0xFF) shl 8) or (raw[3].toInt() and 0xFF)
    val endIdx = totalLen.coerceAtMost(raw.size)
    if (endIdx < ihl) return

    val proto = raw[9].toInt() and 0xFF
    val srcIpInt = bytesToInt(raw, 12)
    val dstIpInt = bytesToInt(raw, 16)
    if (dstIpInt != localIpInt) return

    when (proto) {
      PROTO_UDP -> handleInboundUdp(raw, ihl, endIdx)
      PROTO_TCP -> handleInboundTcp(srcIpInt, raw, ihl, endIdx)
    }
  }

  private fun handleInboundUdp(raw: ByteArray, offset: Int, endIdx: Int) {
    if (endIdx - offset < 8) return
    val srcPort = ((raw[offset].toInt() and 0xFF) shl 8) or (raw[offset + 1].toInt() and 0xFF)
    if (srcPort != 53 || endIdx - offset < 20) return
    val payloadOffset = offset + 8
    val txId = ((raw[payloadOffset].toInt() and 0xFF) shl 8) or (raw[payloadOffset + 1].toInt() and 0xFF)
    val future = pendingDns.remove(txId) ?: return
    val dnsPayload = raw.copyOfRange(payloadOffset, endIdx)
    future.complete(dnsPayload)
  }

  private fun handleInboundTcp(srcIpInt: Int, raw: ByteArray, offset: Int, endIdx: Int) {
    if (endIdx - offset < 20) return
    val srcPort = ((raw[offset].toInt() and 0xFF) shl 8) or (raw[offset + 1].toInt() and 0xFF)
    val dstPort = ((raw[offset + 2].toInt() and 0xFF) shl 8) or (raw[offset + 3].toInt() and 0xFF)
    val key = TcpKey(remoteIpInt = srcIpInt, remotePort = srcPort, localPort = dstPort)
    val conn = tcpConnections[key] ?: return

    val seq = readUint32(raw, offset + 4)
    val ack = readUint32(raw, offset + 8)
    val dataOffset = ((raw[offset + 12].toInt() and 0xF0) ushr 4) * 4
    if (dataOffset < 20 || offset + dataOffset > endIdx) return
    val flags = raw[offset + 13].toInt() and 0xFF
    val window = ((raw[offset + 14].toInt() and 0xFF) shl 8) or (raw[offset + 15].toInt() and 0xFF)
    val payload = if (offset + dataOffset < endIdx) {
      raw.copyOfRange(offset + dataOffset, endIdx)
    } else {
      ByteArray(0)
    }
    conn.onSegment(seq, ack, flags, window, payload)
  }

  private fun tickRetransmits() {
    if (!running.get()) return
    for (conn in tcpConnections.values) {
      conn.checkRetransmits()
    }
  }

  private fun allocateLocalPort(remoteIpInt: Int, remotePort: Int): Int {
    repeat(1024) {
      val candidate = nextEphemeralPort.getAndUpdate { cur ->
        if (cur >= 60000) 40000 else cur + 1
      }
      val key = TcpKey(remoteIpInt, remotePort, candidate)
      if (!tcpConnections.containsKey(key)) return candidate
    }
    throw IOException("No ephemeral ports available")
  }

  fun resolveHost(host: String): ByteArray {
    parseIpv4Literal(host)?.let { return it }
    val normalized = host.lowercase()
    val now = System.currentTimeMillis()
    dnsCache[normalized]?.let { cached ->
      if (cached.expiresAtMs > now) return cached.ipBytes
    }

    var lastError: Exception? = null
    for (dnsServer in dnsIpList) {
      repeat(2) {
        val txId = dnsTxIdCounter.getAndIncrement() and 0xFFFF
        val future = CompletableFuture<ByteArray>()
        pendingDns[txId] = future
        try {
          val dnsQuery = buildDnsQuery(txId, host)
          val udpSrcPort = 50000 + (txId % 10000)
          val udpSegment = buildUdpSegment(localIpBytes, dnsServer, udpSrcPort, 53, dnsQuery)
          val ipPkt = buildIpv4Packet(localIpBytes, dnsServer, PROTO_UDP, udpSegment, ipIdCounter.getAndIncrement())
          sendIpPacket(ipPkt)
          val response = future.get(2_000, TimeUnit.MILLISECONDS)
          val ip = parseDnsAResponse(response, txId)
          if (ip != null) {
            dnsCache[normalized] = CachedDnsEntry(ip, System.currentTimeMillis() + 60_000)
            return ip
          }
        } catch (e: Exception) {
          lastError = e
        } finally {
          pendingDns.remove(txId)
        }
      }
    }
    throw IOException("DNS resolution failed for $host: ${lastError?.message ?: "timeout"}")
  }

  private fun sendTcpSegment(
    remoteIpBytes: ByteArray,
    localPort: Int,
    remotePort: Int,
    seq: Long,
    ack: Long,
    flags: Int,
    window: Int,
    payload: ByteArray,
    options: ByteArray = ByteArray(0),
  ) {
    val headerLen = 20 + options.size
    val dataOffsetByte = ((headerLen / 4) shl 4) and 0xF0
    val tcp = ByteArray(headerLen + payload.size)
    val bb = ByteBuffer.wrap(tcp)
    bb.putShort(localPort.toShort())
    bb.putShort(remotePort.toShort())
    bb.putInt(seq.toInt())
    bb.putInt(ack.toInt())
    bb.put(dataOffsetByte.toByte())
    bb.put(flags.toByte())
    bb.putShort(window.coerceIn(0, 65535).toShort())
    bb.putShort(0) // checksum placeholder
    bb.putShort(0) // urgent pointer
    if (options.isNotEmpty()) bb.put(options)
    if (payload.isNotEmpty()) bb.put(payload)

    val csum = transportChecksum(localIpBytes, remoteIpBytes, PROTO_TCP, tcp)
    tcp[16] = ((csum ushr 8) and 0xFF).toByte()
    tcp[17] = (csum and 0xFF).toByte()

    val ipPkt = buildIpv4Packet(localIpBytes, remoteIpBytes, PROTO_TCP, tcp, ipIdCounter.getAndIncrement())
    sendIpPacket(ipPkt)
  }

  private inner class UserspaceTcpConnection(
    private val key: TcpKey,
    private val remoteIpBytes: ByteArray,
  ) : TunnelConnection {
    private val stateLock = Object()
    private val recvLock = Object()
    private val writeLock = Object()

    private var state = TcpState.CLOSED
    private var sndUna: Long = (random.nextInt() and 0x7FFFFFFF).toLong() + 1000L
    private var sndNxt: Long = sndUna
    private var rcvNxt: Long = 0L
    private var sndWnd: Int = 65535

    private var rstReceived = false
    private var remoteFin = false
    private var closedByLocal = false
    private var finSeq: Long? = null

    private val recvBuffer = ByteArray(MAX_RECV_BUF)
    private var recvHead = 0
    private var recvCount = 0
    private val outOfOrder = TreeMap<Long, ByteArray>()
    private val unacked = LinkedHashMap<Long, UnackedSegment>()

    override val inputStream: InputStream = object : InputStream() {
      override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        synchronized(recvLock) {
          while (recvCount == 0 && !remoteFin && !rstReceived && !closedByLocal) {
            try {
              recvLock.wait(1000)
            } catch (_: InterruptedException) {
              throw IOException("Interrupted while reading")
            }
          }
          if (recvCount == 0) {
            if (rstReceived) throw IOException("Connection reset by peer")
            return -1
          }
          val toRead = minOf(len, recvCount)
          for (i in 0 until toRead) {
            b[off + i] = recvBuffer[(recvHead + i) % MAX_RECV_BUF]
          }
          recvHead = (recvHead + toRead) % MAX_RECV_BUF
          recvCount -= toRead
          return toRead
        }
      }
    }

    override val outputStream: OutputStream = object : OutputStream() {
      override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

      override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        writeBytes(b, off, len)
      }
    }

    fun connect(timeoutMs: Int) {
      val synOptions = byteArrayOf(
        0x02, 0x04,
        ((mss ushr 8) and 0xFF).toByte(),
        (mss and 0xFF).toByte(),
      )
      val synSeq: Long
      synchronized(stateLock) {
        state = TcpState.SYN_SENT
        synSeq = sndUna
        sndNxt = (synSeq + 1L) and 0xFFFFFFFFL
      }

      val deadline = System.currentTimeMillis() + timeoutMs
      var nextSend = 0L
      while (true) {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
          if (state == TcpState.ESTABLISHED) return
          if (rstReceived) throw IOException("Connection refused (RST)")
          if (state == TcpState.CLOSED && closedByLocal) throw IOException("Connection closed")
        }
        if (now >= deadline) {
          throw IOException("TCP connect timed out to ${InetAddress.getByAddress(remoteIpBytes).hostAddress}:${key.remotePort}")
        }
        if (now >= nextSend) {
          sendTcpSegment(
            remoteIpBytes = remoteIpBytes,
            localPort = key.localPort,
            remotePort = key.remotePort,
            seq = synSeq,
            ack = 0L,
            flags = FLAG_SYN,
            window = currentRcvWindow(),
            payload = ByteArray(0),
            options = synOptions,
          )
          nextSend = now + 1_200L
        }
        synchronized(stateLock) {
          val waitMs = (minOf(deadline, nextSend) - System.currentTimeMillis()).coerceIn(10L, 250L)
          try {
            stateLock.wait(waitMs)
          } catch (_: InterruptedException) {
            throw IOException("TCP connect interrupted")
          }
        }
      }
    }

    fun onSegment(seq: Long, ack: Long, flags: Int, window: Int, payload: ByteArray) {
      val isRst = (flags and FLAG_RST) != 0
      val isSyn = (flags and FLAG_SYN) != 0
      val isAck = (flags and FLAG_ACK) != 0
      val isFin = (flags and FLAG_FIN) != 0

      if (isRst) {
        synchronized(stateLock) {
          rstReceived = true
          state = TcpState.CLOSED
          unacked.clear()
          stateLock.notifyAll()
        }
        synchronized(recvLock) { recvLock.notifyAll() }
        tcpConnections.remove(key)
        return
      }

      synchronized(stateLock) {
        if (state == TcpState.SYN_SENT && isSyn && isAck) {
          if (ack == ((sndUna + 1L) and 0xFFFFFFFFL)) {
            sndUna = ack
            rcvNxt = (seq + 1L) and 0xFFFFFFFFL
            sndWnd = window.coerceAtLeast(mss)
            state = TcpState.ESTABLISHED
            sendTcpSegment(
              remoteIpBytes = remoteIpBytes,
              localPort = key.localPort,
              remotePort = key.remotePort,
              seq = sndNxt,
              ack = rcvNxt,
              flags = FLAG_ACK,
              window = currentRcvWindow(),
              payload = ByteArray(0),
            )
            stateLock.notifyAll()
          }
          return
        }

        if (isAck) {
          processAck(ack, window)
        }

        if (state != TcpState.ESTABLISHED && state != TcpState.FIN_WAIT_1 && state != TcpState.FIN_WAIT_2) {
          return
        }

        var sendAck = false
        if (payload.isNotEmpty()) {
          sendAck = true
          deliverPayload(seq, payload)
        }
        if (isFin) {
          sendAck = true
          val expectedFinSeq = (seq + payload.size.toLong()) and 0xFFFFFFFFL
          finSeq = expectedFinSeq
          maybeAdvanceFin()
        }
        if (sendAck) {
          sendTcpSegment(
            remoteIpBytes = remoteIpBytes,
            localPort = key.localPort,
            remotePort = key.remotePort,
            seq = sndNxt,
            ack = rcvNxt,
            flags = FLAG_ACK,
            window = currentRcvWindow(),
            payload = ByteArray(0),
          )
        }
      }
    }

    private fun processAck(ack: Long, window: Int) {
      sndWnd = window.coerceAtLeast(mss)
      if (seqDiff(ack, sndUna) > 0 && seqDiff(ack, sndNxt) <= 0) {
        sndUna = ack
        val iter = unacked.entries.iterator()
        while (iter.hasNext()) {
          val seg = iter.next().value
          val segEnd = (seg.seq + seg.payload.size.toLong()) and 0xFFFFFFFFL
          if (seqDiff(segEnd, ack) <= 0) {
            iter.remove()
          }
        }
        stateLock.notifyAll()
      }
      if (state == TcpState.FIN_WAIT_1 && unacked.isEmpty()) {
        state = TcpState.FIN_WAIT_2
        stateLock.notifyAll()
      }
    }

    private fun deliverPayload(seq: Long, payload: ByteArray) {
      val diff = seqDiff(seq, rcvNxt)
      if (diff == 0) {
        appendRecvBytes(payload)
        rcvNxt = (rcvNxt + payload.size.toLong()) and 0xFFFFFFFFL
        drainOutOfOrder()
      } else if (diff < 0) {
        val overlap = -diff
        if (overlap < payload.size) {
          val tail = payload.copyOfRange(overlap, payload.size)
          appendRecvBytes(tail)
          rcvNxt = (rcvNxt + tail.size.toLong()) and 0xFFFFFFFFL
          drainOutOfOrder()
        }
      } else if (diff < MAX_RECV_BUF) {
        outOfOrder[seq] = payload
      }
      maybeAdvanceFin()
    }

    private fun drainOutOfOrder() {
      while (outOfOrder.isNotEmpty()) {
        val matchingKey = outOfOrder.keys.firstOrNull { seqDiff(it, rcvNxt) <= 0 } ?: break
        val seg = outOfOrder.remove(matchingKey)!!
        val diff = seqDiff(matchingKey, rcvNxt)
        if (diff == 0) {
          appendRecvBytes(seg)
          rcvNxt = (rcvNxt + seg.size.toLong()) and 0xFFFFFFFFL
        } else {
          val overlap = -diff
          if (overlap < seg.size) {
            val tail = seg.copyOfRange(overlap, seg.size)
            appendRecvBytes(tail)
            rcvNxt = (rcvNxt + tail.size.toLong()) and 0xFFFFFFFFL
          }
        }
      }
    }

    private fun maybeAdvanceFin() {
      val fSeq = finSeq ?: return
      if (!remoteFin && fSeq == rcvNxt) {
        rcvNxt = (rcvNxt + 1L) and 0xFFFFFFFFL
        remoteFin = true
        synchronized(recvLock) { recvLock.notifyAll() }
      }
    }

    private fun appendRecvBytes(data: ByteArray) {
      synchronized(recvLock) {
        val space = MAX_RECV_BUF - recvCount
        val toCopy = minOf(space, data.size)
        for (i in 0 until toCopy) {
          recvBuffer[(recvHead + recvCount + i) % MAX_RECV_BUF] = data[i]
        }
        recvCount += toCopy
        recvLock.notifyAll()
      }
    }

    private fun writeBytes(b: ByteArray, off: Int, len: Int) {
      synchronized(writeLock) {
        var pos = 0
        while (pos < len) {
          val chunkSize = minOf(mss, len - pos)
          val chunk = b.copyOfRange(off + pos, off + pos + chunkSize)
          val seqToSend: Long
          val ackToSend: Long
          synchronized(stateLock) {
            while (unackedBytesLocked() >= minOf(sndWnd, 64 * 1024).coerceAtLeast(mss) &&
              state == TcpState.ESTABLISHED &&
              !rstReceived &&
              !closedByLocal
            ) {
              try {
                stateLock.wait(250)
              } catch (_: InterruptedException) {
                throw IOException("TCP write interrupted")
              }
            }
            if (rstReceived || closedByLocal || state != TcpState.ESTABLISHED) {
              throw IOException("TCP socket is not connected")
            }
            seqToSend = sndNxt
            ackToSend = rcvNxt
            sndNxt = (sndNxt + chunk.size.toLong()) and 0xFFFFFFFFL
            unacked[seqToSend] = UnackedSegment(seqToSend, chunk, System.currentTimeMillis(), 0)
          }
          sendTcpSegment(
            remoteIpBytes = remoteIpBytes,
            localPort = key.localPort,
            remotePort = key.remotePort,
            seq = seqToSend,
            ack = ackToSend,
            flags = FLAG_ACK or FLAG_PSH,
            window = currentRcvWindow(),
            payload = chunk,
          )
          pos += chunkSize
        }
      }
    }

    fun checkRetransmits() {
      val toResend = mutableListOf<Pair<UnackedSegment, Long>>()
      var shouldReset = false
      synchronized(stateLock) {
        if (state != TcpState.ESTABLISHED && state != TcpState.FIN_WAIT_1) return
        val now = System.currentTimeMillis()
        for (seg in unacked.values) {
          val rto = (600L shl seg.retries.coerceAtMost(3)).coerceAtMost(4_000L)
          if (now - seg.lastSentMs >= rto) {
            if (seg.retries >= 8) {
              shouldReset = true
              break
            }
            seg.retries++
            seg.lastSentMs = now
            toResend.add(seg to rcvNxt)
          }
        }
        if (shouldReset) {
          rstReceived = true
          state = TcpState.CLOSED
          unacked.clear()
          stateLock.notifyAll()
        }
      }
      if (shouldReset) {
        synchronized(recvLock) { recvLock.notifyAll() }
        tcpConnections.remove(key)
        LogStore.w(TAG, "TCP retransmit limit reached for port ${key.remotePort}")
        return
      }
      for ((seg, ackNow) in toResend) {
        sendTcpSegment(
          remoteIpBytes = remoteIpBytes,
          localPort = key.localPort,
          remotePort = key.remotePort,
          seq = seg.seq,
          ack = ackNow,
          flags = FLAG_ACK or FLAG_PSH,
          window = currentRcvWindow(),
          payload = seg.payload,
        )
      }
    }

    override fun close() {
      var finSeqToSend: Long? = null
      var ackNow = 0L
      synchronized(stateLock) {
        if (closedByLocal) return
        closedByLocal = true
        if (state == TcpState.ESTABLISHED) {
          state = TcpState.FIN_WAIT_1
          finSeqToSend = sndNxt
          ackNow = rcvNxt
          sndNxt = (sndNxt + 1L) and 0xFFFFFFFFL
        } else {
          state = TcpState.CLOSED
        }
        unacked.clear()
        stateLock.notifyAll()
      }
      synchronized(recvLock) { recvLock.notifyAll() }
      if (finSeqToSend != null) {
        runCatching {
          sendTcpSegment(
            remoteIpBytes = remoteIpBytes,
            localPort = key.localPort,
            remotePort = key.remotePort,
            seq = finSeqToSend!!,
            ack = ackNow,
            flags = FLAG_FIN or FLAG_ACK,
            window = currentRcvWindow(),
            payload = ByteArray(0),
          )
        }
      }
      tcpConnections.remove(key)
    }

    fun forceClose() {
      synchronized(stateLock) {
        closedByLocal = true
        state = TcpState.CLOSED
        unacked.clear()
        stateLock.notifyAll()
      }
      synchronized(recvLock) { recvLock.notifyAll() }
      tcpConnections.remove(key)
    }

    private fun unackedBytesLocked(): Int = unacked.values.sumOf { it.payload.size }

    private fun currentRcvWindow(): Int = synchronized(recvLock) {
      (MAX_RECV_BUF - recvCount).coerceIn(0, 65535)
    }
  }

  private enum class TcpState { CLOSED, SYN_SENT, ESTABLISHED, FIN_WAIT_1, FIN_WAIT_2 }

  private data class TcpKey(val remoteIpInt: Int, val remotePort: Int, val localPort: Int)

  private data class CachedDnsEntry(val ipBytes: ByteArray, val expiresAtMs: Long)

  private class UnackedSegment(
    val seq: Long,
    val payload: ByteArray,
    var lastSentMs: Long,
    var retries: Int,
  )

  companion object {
    private const val TAG = "NetStack"
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    private const val FLAG_FIN = 0x01
    private const val FLAG_SYN = 0x02
    private const val FLAG_RST = 0x04
    private const val FLAG_PSH = 0x08
    private const val FLAG_ACK = 0x10

    private const val MAX_RECV_BUF = 256 * 1024

    fun seqDiff(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

    fun parseIpv4Literal(host: String): ByteArray? {
      val parts = host.trim().split('.')
      if (parts.size != 4) return null
      val out = ByteArray(4)
      for (i in 0 until 4) {
        val v = parts[i].toIntOrNull() ?: return null
        if (v !in 0..255) return null
        out[i] = v.toByte()
      }
      return out
    }

    fun bytesToInt(bytes: ByteArray, offset: Int = 0): Int =
      ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

    fun readUint32(bytes: ByteArray, offset: Int): Long =
      bytesToInt(bytes, offset).toLong() and 0xFFFFFFFFL

    fun buildIpv4Packet(
      srcIp: ByteArray,
      dstIp: ByteArray,
      proto: Int,
      payload: ByteArray,
      ipId: Int = 1,
    ): ByteArray {
      val totalLen = 20 + payload.size
      val pkt = ByteArray(totalLen)
      pkt[0] = 0x45
      pkt[1] = 0x00
      pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
      pkt[3] = (totalLen and 0xFF).toByte()
      pkt[4] = ((ipId ushr 8) and 0xFF).toByte()
      pkt[5] = (ipId and 0xFF).toByte()
      pkt[6] = 0x40 // Don't Fragment
      pkt[7] = 0x00
      pkt[8] = 64 // TTL
      pkt[9] = proto.toByte()
      System.arraycopy(srcIp, 0, pkt, 12, 4)
      System.arraycopy(dstIp, 0, pkt, 16, 4)
      val csum = internetChecksum(pkt, 0, 20)
      pkt[10] = ((csum ushr 8) and 0xFF).toByte()
      pkt[11] = (csum and 0xFF).toByte()
      System.arraycopy(payload, 0, pkt, 20, payload.size)
      return pkt
    }

    fun buildUdpSegment(
      srcIp: ByteArray,
      dstIp: ByteArray,
      srcPort: Int,
      dstPort: Int,
      payload: ByteArray,
    ): ByteArray {
      val len = 8 + payload.size
      val udp = ByteArray(len)
      udp[0] = ((srcPort ushr 8) and 0xFF).toByte()
      udp[1] = (srcPort and 0xFF).toByte()
      udp[2] = ((dstPort ushr 8) and 0xFF).toByte()
      udp[3] = (dstPort and 0xFF).toByte()
      udp[4] = ((len ushr 8) and 0xFF).toByte()
      udp[5] = (len and 0xFF).toByte()
      System.arraycopy(payload, 0, udp, 8, payload.size)
      val csum = transportChecksum(srcIp, dstIp, PROTO_UDP, udp)
      val finalCsum = if (csum == 0) 0xFFFF else csum
      udp[6] = ((finalCsum ushr 8) and 0xFF).toByte()
      udp[7] = (finalCsum and 0xFF).toByte()
      return udp
    }

    fun internetChecksum(data: ByteArray, offset: Int, length: Int): Int {
      var sum = 0L
      var i = offset
      val end = offset + length
      while (i + 1 < end) {
        val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
        sum += word
        i += 2
      }
      if (i < end) {
        sum += (data[i].toInt() and 0xFF) shl 8
      }
      while ((sum ushr 16) != 0L) {
        sum = (sum and 0xFFFFL) + (sum ushr 16)
      }
      return (sum.inv() and 0xFFFFL).toInt()
    }

    fun transportChecksum(srcIp: ByteArray, dstIp: ByteArray, proto: Int, segment: ByteArray): Int {
      var sum = 0L
      for (i in 0 until 4 step 2) {
        sum += ((srcIp[i].toInt() and 0xFF) shl 8) or (srcIp[i + 1].toInt() and 0xFF)
        sum += ((dstIp[i].toInt() and 0xFF) shl 8) or (dstIp[i + 1].toInt() and 0xFF)
      }
      sum += proto.toLong()
      sum += segment.size.toLong()
      var i = 0
      while (i + 1 < segment.size) {
        sum += ((segment[i].toInt() and 0xFF) shl 8) or (segment[i + 1].toInt() and 0xFF)
        i += 2
      }
      if (i < segment.size) {
        sum += (segment[i].toInt() and 0xFF) shl 8
      }
      while ((sum ushr 16) != 0L) {
        sum = (sum and 0xFFFFL) + (sum ushr 16)
      }
      return (sum.inv() and 0xFFFFL).toInt()
    }

    fun buildDnsQuery(txId: Int, host: String): ByteArray {
      val out = ByteArrayOutputStream()
      out.write((txId ushr 8) and 0xFF)
      out.write(txId and 0xFF)
      out.write(0x01); out.write(0x00) // Standard query, RD=1
      out.write(0x00); out.write(0x01) // QDCOUNT=1
      out.write(0x00); out.write(0x00) // ANCOUNT=0
      out.write(0x00); out.write(0x00) // NSCOUNT=0
      out.write(0x00); out.write(0x00) // ARCOUNT=0
      for (label in host.trimEnd('.').split('.')) {
        val bytes = label.toByteArray(Charsets.US_ASCII)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
      }
      out.write(0x00) // root label
      out.write(0x00); out.write(0x01) // QTYPE = A
      out.write(0x00); out.write(0x01) // QCLASS = IN
      return out.toByteArray()
    }

    fun parseDnsAResponse(pkt: ByteArray, expectedTxId: Int): ByteArray? {
      if (pkt.size < 12) return null
      val txId = ((pkt[0].toInt() and 0xFF) shl 8) or (pkt[1].toInt() and 0xFF)
      if (txId != expectedTxId) return null
      val qdCount = ((pkt[4].toInt() and 0xFF) shl 8) or (pkt[5].toInt() and 0xFF)
      val anCount = ((pkt[6].toInt() and 0xFF) shl 8) or (pkt[7].toInt() and 0xFF)
      if (anCount == 0) return null

      var pos = 12
      repeat(qdCount) {
        pos = skipDnsName(pkt, pos) ?: return null
        pos += 4 // QTYPE + QCLASS
        if (pos > pkt.size) return null
      }
      repeat(anCount) {
        pos = skipDnsName(pkt, pos) ?: return null
        if (pos + 10 > pkt.size) return null
        val type = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
        val rdLen = ((pkt[pos + 8].toInt() and 0xFF) shl 8) or (pkt[pos + 9].toInt() and 0xFF)
        pos += 10
        if (pos + rdLen > pkt.size) return null
        if (type == 1 && rdLen == 4) {
          return pkt.copyOfRange(pos, pos + 4)
        }
        pos += rdLen
      }
      return null
    }

    private fun skipDnsName(pkt: ByteArray, start: Int): Int? {
      var pos = start
      while (pos < pkt.size) {
        val len = pkt[pos].toInt() and 0xFF
        if (len == 0) return pos + 1
        if ((len and 0xC0) == 0xC0) {
          return if (pos + 2 <= pkt.size) pos + 2 else null
        }
        pos += 1 + len
      }
      return null
    }
  }
}
