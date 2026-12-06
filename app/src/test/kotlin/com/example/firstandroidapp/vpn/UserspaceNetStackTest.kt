package com.example.firstandroidapp.vpn

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class UserspaceNetStackTest {
  @Test
  fun buildsValidIpv4AndUdpChecksums() {
    val src = byteArrayOf(10, 8, 0, 2)
    val dst = byteArrayOf(1, 1, 1, 1)
    val payload = "ping".toByteArray()
    val udp = UserspaceNetStack.buildUdpSegment(src, dst, 51234, 53, payload)
    val ip = UserspaceNetStack.buildIpv4Packet(src, dst, UserspaceNetStack.PROTO_UDP, udp, 7)

    assertEquals(0, UserspaceNetStack.internetChecksum(ip, 0, 20))
    assertEquals(0, UserspaceNetStack.transportChecksum(src, dst, UserspaceNetStack.PROTO_UDP, udp))
  }

  @Test
  fun parsesCompressedDnsAResponse() {
    val txId = 0x1234
    val query = UserspaceNetStack.buildDnsQuery(txId, "example.com")
    val resp = ByteArrayOutputStream()
    // Copy txId, set response flags 0x8180, qd=1, an=1, ns=0, ar=0
    resp.write(txId ushr 8); resp.write(txId and 0xFF)
    resp.write(0x81); resp.write(0x80)
    resp.write(0x00); resp.write(0x01)
    resp.write(0x00); resp.write(0x01)
    resp.write(0x00); resp.write(0x00)
    resp.write(0x00); resp.write(0x00)
    // Question section from query[12..]
    resp.write(query, 12, query.size - 12)
    // Answer: compressed pointer 0xC0 0x0C, TYPE=1 (A), CLASS=1 (IN), TTL=60, RDLEN=4, 93.184.216.34
    resp.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01, 0, 0, 0, 60, 0, 4, 93, 184.toByte(), 216.toByte(), 34))

    val ip = UserspaceNetStack.parseDnsAResponse(resp.toByteArray(), txId)
    assertNotNull(ip)
    assertArrayEquals(byteArrayOf(93, 184.toByte(), 216.toByte(), 34), ip)
  }

  @Test
  fun completesTcpHandshakeAndRelaysPayload() {
    val localIp = "10.8.0.2"
    val remoteIp = "93.184.216.34"
    val localIpBytes = byteArrayOf(10, 8, 0, 2)
    val remoteIpBytes = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)
    val exec = Executors.newSingleThreadExecutor()

    lateinit var stack: UserspaceNetStack
    val serverSeqStart = 50000L
    var serverRcvNxt = 0L
    val serverReceivedData = ByteArrayOutputStream()

    fun sendFromPeer(srcPort: Int, dstPort: Int, seq: Long, ack: Long, flags: Int, payload: ByteArray) {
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
      val csum = UserspaceNetStack.transportChecksum(remoteIpBytes, localIpBytes, UserspaceNetStack.PROTO_TCP, tcp)
      tcp[16] = ((csum ushr 8) and 0xFF).toByte()
      tcp[17] = (csum and 0xFF).toByte()
      val ipPkt = UserspaceNetStack.buildIpv4Packet(remoteIpBytes, localIpBytes, UserspaceNetStack.PROTO_TCP, tcp, 99)
      stack.onInboundIpPacket(ipPkt)
    }

    stack = UserspaceNetStack(
      localIp = localIp,
      dnsServers = listOf("1.1.1.1"),
      mtu = 1400,
      sendIpPacket = { rawIp ->
        val ihl = (rawIp[0].toInt() and 0x0F) * 4
        val srcPort = ((rawIp[ihl].toInt() and 0xFF) shl 8) or (rawIp[ihl + 1].toInt() and 0xFF)
        val dstPort = ((rawIp[ihl + 2].toInt() and 0xFF) shl 8) or (rawIp[ihl + 3].toInt() and 0xFF)
        val seq = UserspaceNetStack.readUint32(rawIp, ihl + 4)
        val dataOff = ((rawIp[ihl + 12].toInt() and 0xF0) ushr 4) * 4
        val flags = rawIp[ihl + 13].toInt() and 0xFF
        val payload = rawIp.copyOfRange(ihl + dataOff, rawIp.size)

        if ((flags and 0x02) != 0) {
          // Received SYN -> respond SYN+ACK
          serverRcvNxt = (seq + 1L) and 0xFFFFFFFFL
          exec.execute {
            sendFromPeer(dstPort, srcPort, serverSeqStart, serverRcvNxt, 0x12, ByteArray(0))
          }
        } else if (payload.isNotEmpty()) {
          // Received data -> ACK and echo back + FIN
          synchronized(serverReceivedData) {
            serverReceivedData.write(payload)
          }
          serverRcvNxt = (seq + payload.size.toLong()) and 0xFFFFFFFFL
          exec.execute {
            sendFromPeer(dstPort, srcPort, serverSeqStart + 1L, serverRcvNxt, 0x18, payload)
            sendFromPeer(dstPort, srcPort, serverSeqStart + 1L + payload.size, serverRcvNxt, 0x11, ByteArray(0))
          }
        }
      },
    )

    try {
      stack.connect(remoteIp, 80, 5_000).use { conn ->
        val msg = "GET / HTTP/1.1\r\n\r\n".toByteArray()
        conn.outputStream.write(msg)
        conn.outputStream.flush()

        val readBack = conn.inputStream.readBytes()
        assertArrayEquals(msg, serverReceivedData.toByteArray())
        assertArrayEquals(msg, readBack)
      }
    } finally {
      stack.stop()
      exec.shutdownNow()
    }
  }
}
