package com.example.firstandroidapp.vpn

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.system.OsConstants
import com.example.firstandroidapp.data.LogLevel
import com.example.firstandroidapp.data.LogStore
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream
import java.util.LinkedList
import java.util.concurrent.atomic.AtomicBoolean

data class TunnelConfig(
  val localIp: String,
  val prefixLength: Int = 24,
  val dnsServers: List<String> = emptyList(),
  val gateway: String? = null,
  val mtu: Int = 1400,
)

data class PushReplyParams(
  val localIp: String?,
  val dnsServers: List<String>,
)

class IcsOpenVpnEngine(
  private val context: Context,
  private val rawConfig: String,
  private val username: String,
  private val password: String,
  private val onStageUpdate: (String) -> Unit,
  private val onTunnelReady: (TunnelConfig, sendIpPacket: (ByteArray) -> Unit) -> ((ByteArray) -> Unit),
  private val onDisconnected: (String?) -> Unit,
) {
  private val running = AtomicBoolean(false)
  private val stoppedManually = AtomicBoolean(false)
  private val mgmtConnected = AtomicBoolean(false)

  private var process: Process? = null
  private var serverSocket: LocalServerSocket? = null
  private var serverLocalSocket: LocalSocket? = null
  private var mgmtSocket: LocalSocket? = null
  private var mgmtOut: OutputStream? = null
  private var fdLocal: FileDescriptor? = null
  private val tunWriteLock = Any()

  private val fdQueue = LinkedList<FileDescriptor>()
  private var tunnelIp: String = DEFAULT_TUNNEL_IP
  private var tunnelMtu: Int = 1400
  private val dnsServers = mutableListOf<String>()

  private var mgmtThread: Thread? = null
  private var stdoutThread: Thread? = null
  private var tunReaderThread: Thread? = null

  private val cacheConfigFile = File(context.cacheDir, "runtime_profile.ovpn")
  private val mgmtSocketFile = File(context.cacheDir, "ovpn_mgmtsocket")

  fun start() {
    if (!running.compareAndSet(false, true)) return
    stoppedManually.set(false)

    val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    val ovpnExec = File(nativeDir, "libovpnexec.so")
    if (!ovpnExec.exists()) {
      running.set(false)
      onDisconnected("OpenVPN binary missing at ${ovpnExec.absolutePath}")
      return
    }
    if (!ovpnExec.canExecute()) {
      runCatching { ovpnExec.setExecutable(true, true) }
    }

    runCatching { mgmtSocketFile.delete() }
    val localBind = LocalSocket()
    try {
      localBind.bind(
        LocalSocketAddress(mgmtSocketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
      )
      serverLocalSocket = localBind
      serverSocket = LocalServerSocket(localBind.fileDescriptor)
    } catch (e: IOException) {
      running.set(false)
      runCatching { localBind.close() }
      onDisconnected("Failed to open OpenVPN management socket: ${e.message}")
      return
    }

    val sanitized = sanitizeConfig(rawConfig, mgmtSocketFile.absolutePath)
    cacheConfigFile.writeText(sanitized)

    val worker = Thread(::runEngine, "IcsOpenVPN-Mgmt").apply { isDaemon = true }
    mgmtThread = worker
    worker.start()

    try {
      val pb = ProcessBuilder(
        ovpnExec.absolutePath,
        "--config",
        cacheConfigFile.absolutePath,
      )
      val existingLd = pb.environment()["LD_LIBRARY_PATH"]
      pb.environment()["LD_LIBRARY_PATH"] = if (existingLd.isNullOrBlank()) {
        nativeDir.absolutePath
      } else {
        "${nativeDir.absolutePath}:$existingLd"
      }
      pb.environment()["TMPDIR"] = context.cacheDir.absolutePath
      pb.redirectErrorStream(true)

      LogStore.i(TAG, "Launching ics-openvpn (libovpnexec.so)")
      val proc = pb.start()
      process = proc

      val outThread = Thread {
        try {
          proc.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
              if (line.isNotBlank() && !mgmtConnected.get()) {
                LogStore.d(TAG, line)
              }
            }
          }
        } catch (_: Exception) {
          // Process stream closed
        }
      }.apply {
        isDaemon = true
        name = "IcsOpenVPN-Stdout"
      }
      stdoutThread = outThread
      outThread.start()
    } catch (e: Exception) {
      stop()
      onDisconnected("Failed to launch OpenVPN binary: ${e.message}")
    }
  }

  fun stop() {
    stoppedManually.set(true)
    if (!running.compareAndSet(true, false)) return
    sendMgmtCommand("signal SIGINT\n")
    cleanupResources()
  }

  private fun runEngine() {
    var disconnectError: String? = null
    try {
      val server = serverSocket ?: throw IOException("Management server socket closed")
      val sock = server.accept()
      mgmtConnected.set(true)
      mgmtSocket = sock
      mgmtOut = sock.outputStream
      runCatching { server.close() }
      runCatching { serverLocalSocket?.close() }
      serverSocket = null
      serverLocalSocket = null

      sendMgmtCommand("version 3\n")

      val inp = sock.inputStream
      val buffer = ByteArray(4096)
      var pending = ""

      while (running.get()) {
        val read = inp.read(buffer)
        if (read == -1) break

        val ancFds = runCatching { sock.ancillaryFileDescriptors }.getOrNull()
        if (ancFds != null) {
          fdQueue.addAll(ancFds)
        }

        pending += String(buffer, 0, read, Charsets.UTF_8)
        while (pending.contains('\n')) {
          val idx = pending.indexOf('\n')
          val line = pending.substring(0, idx).trimEnd('\r')
          pending = pending.substring(idx + 1)
          val fatalError = handleManagementLine(line)
          if (fatalError != null) {
            disconnectError = fatalError
            running.set(false)
            break
          }
        }
      }
    } catch (e: Exception) {
      if (running.get() && !stoppedManually.get()) {
        disconnectError = e.message ?: e::class.java.simpleName
        LogStore.e(TAG, "Management loop error: $disconnectError")
      }
    } finally {
      val wasManual = stoppedManually.get()
      running.set(false)
      cleanupResources()
      if (!wasManual) {
        val exitCode = runCatching { process?.waitFor() }.getOrNull()
        val finalErr = disconnectError ?: if (exitCode != null && exitCode != 0) {
          "OpenVPN exited with code $exitCode"
        } else {
          "OpenVPN disconnected"
        }
        onDisconnected(finalErr)
      }
    }
  }

  private fun handleManagementLine(line: String): String? {
    if (line.isEmpty() || line.startsWith("SUCCESS:")) return null
    if (line.startsWith("ERROR:")) {
      val err = line.removePrefix("ERROR:").trim()
      LogStore.e(TAG, "MGMT ERROR: $err")
      return null
    }
    if (line.startsWith("PROTECTFD: ")) {
      fdQueue.pollFirst()?.let { runCatching { Os.close(it) } }
      return null
    }
    if (!line.startsWith(">") || !line.contains(":")) {
      return null
    }

    val colon = line.indexOf(':')
    val cmd = line.substring(1, colon)
    val arg = line.substring(colon + 1)

    when (cmd) {
      "INFO", "BYTECOUNT", "INFOMSG" -> Unit
      "HOLD" -> {
        val waitSecs = arg.substringAfter(':', "0").toIntOrNull() ?: 0
        if (waitSecs > 1) {
          onStageUpdate("Waiting ${waitSecs}s before retry...")
          runCatching { Thread.sleep((waitSecs * 1000L).coerceAtMost(2_000L)) }
        }
        sendMgmtCommand("state on\n")
        sendMgmtCommand("log on all\n")
        sendMgmtCommand("bytecount 2\n")
        sendMgmtCommand("hold release\n")
      }
      "STATE" -> {
        val parts = arg.split(',', limit = 3)
        val stateName = parts.getOrNull(1).orEmpty()
        if (stateName == "GET_CONFIG") {
          dnsServers.clear()
        }
        val stage = when (stateName) {
          "RESOLVE" -> "Resolving OpenVPN server..."
          "TCP_CONNECT" -> "Connecting TCP to OpenVPN..."
          "WAIT" -> "Waiting for OpenVPN server..."
          "AUTH" -> "Authenticating with OpenVPN..."
          "GET_CONFIG" -> "Fetching OpenVPN tunnel config..."
          "ASSIGN_IP" -> "Configuring OpenVPN tunnel..."
          "CONNECTED" -> "OpenVPN tunnel established"
          "RECONNECTING" -> "Reconnecting to OpenVPN..."
          else -> null
        }
        if (stage != null) {
          onStageUpdate(stage)
        }
      }
      "LOG" -> {
        val parts = arg.split(',', limit = 3)
        if (parts.size == 3) {
          val level = when (parts[1]) {
            "F", "N", "E" -> LogLevel.ERROR
            "W" -> LogLevel.WARN
            "D" -> LogLevel.DEBUG
            else -> LogLevel.INFO
          }
          val msg = parts[2]
          if (!msg.startsWith("MANAGEMENT: CMD")) {
            LogStore.append(level, TAG, msg)
          }
          if (msg.contains("PUSH_REPLY,")) {
            parsePushReply(msg)?.let { parsed ->
              if (parsed.localIp != null && tunnelIp == DEFAULT_TUNNEL_IP) {
                tunnelIp = parsed.localIp
              }
              for (dns in parsed.dnsServers) {
                if (!dnsServers.contains(dns)) {
                  dnsServers.add(dns)
                }
              }
            }
          }
        }
      }
      "PASSWORD" -> {
        if (arg.startsWith("Verification Failed", ignoreCase = true)) {
          LogStore.e(TAG, "OpenVPN authentication failed (AUTH_FAILED)")
          return "Authentication failed (AUTH_FAILED)"
        }
        if (arg.startsWith("Need", ignoreCase = true)) {
          val p1 = arg.indexOf('\'')
          val p2 = arg.indexOf('\'', p1 + 1)
          val authType = if (p1 >= 0 && p2 > p1) arg.substring(p1 + 1, p2) else "Auth"
          if (authType == "Auth") {
            sendMgmtCommand("username \"Auth\" \"${escapeMgmtString(username)}\"\n")
            sendMgmtCommand("password \"Auth\" \"${escapeMgmtString(password)}\"\n")
          } else {
            sendMgmtCommand("password \"${escapeMgmtString(authType)}\" \"${escapeMgmtString(password)}\"\n")
          }
        }
      }
      "NEED-OK" -> {
        val p1 = arg.indexOf('\'')
        val p2 = arg.indexOf('\'', p1 + 1)
        if (p1 < 0 || p2 <= p1) return null
        val needed = arg.substring(p1 + 1, p2)
        val extra = arg.substringAfter(':', "").trim()
        when (needed) {
          "PROTECTFD" -> {
            fdQueue.pollFirst()?.let { runCatching { Os.close(it) } }
            sendMgmtCommand("needok 'PROTECTFD' ok\n")
          }
          "IFCONFIG" -> {
            val tokens = extra.split(' ').filter { it.isNotEmpty() }
            if (tokens.isNotEmpty()) tunnelIp = tokens[0]
            if (tokens.size >= 3) tunnelMtu = tokens[2].toIntOrNull() ?: tunnelMtu
            LogStore.d(TAG, "IFCONFIG -> ip=$tunnelIp mtu=$tunnelMtu (raw='$extra')")
            sendMgmtCommand("needok 'IFCONFIG' ok\n")
          }
          "DNSSERVER", "DNS6SERVER" -> {
            if (needed == "DNSSERVER" && extra.isNotBlank()) {
              if (!dnsServers.contains(extra)) {
                dnsServers.add(extra)
              }
              LogStore.d(TAG, "DNSSERVER -> $extra")
            }
            sendMgmtCommand("needok '$needed' ok\n")
          }
          "PERSIST_TUN_ACTION" -> {
            val action = if (fdLocal != null) "NOACTION" else "OPEN_BEFORE_CLOSE"
            sendMgmtCommand("needok 'PERSIST_TUN_ACTION' $action\n")
          }
          "OPENTUN" -> {
            if (!openUserspaceTunAndSendFd()) {
              sendMgmtCommand("needok 'OPENTUN' cancel\n")
              return "Failed to create OpenVPN userspace socket pair"
            }
          }
          else -> {
            sendMgmtCommand("needok '$needed' ok\n")
          }
        }
      }
    }
    return null
  }

  private fun openUserspaceTunAndSendFd(): Boolean {
    val sock = mgmtSocket ?: return false
    val fdForOpenVpn = FileDescriptor()
    val fdForApp = FileDescriptor()
    return try {
      Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM, 0, fdForOpenVpn, fdForApp)
      runCatching {
        Os.setsockoptInt(fdForApp, OsConstants.SOL_SOCKET, OsConstants.SO_RCVBUF, 512 * 1024)
        Os.setsockoptInt(fdForApp, OsConstants.SOL_SOCKET, OsConstants.SO_SNDBUF, 512 * 1024)
        Os.setsockoptInt(fdForOpenVpn, OsConstants.SOL_SOCKET, OsConstants.SO_RCVBUF, 512 * 1024)
        Os.setsockoptInt(fdForOpenVpn, OsConstants.SOL_SOCKET, OsConstants.SO_SNDBUF, 512 * 1024)
      }

      sock.setFileDescriptorsForSend(arrayOf(fdForOpenVpn))
      sendMgmtCommand("needok 'OPENTUN' ok\n")
      sock.setFileDescriptorsForSend(null)
      runCatching { Os.close(fdForOpenVpn) }

      fdLocal = fdForApp

      val effectiveDns = (dnsServers + listOf("1.1.1.1", "8.8.8.8")).distinct()
      LogStore.i(TAG, "Opening userspace TUN: ip=$tunnelIp mtu=$tunnelMtu dns=$effectiveDns")

      val loggedFirstTx = AtomicBoolean(false)
      val loggedFirstRx = AtomicBoolean(false)

      val cfg = TunnelConfig(
        localIp = tunnelIp,
        prefixLength = 24,
        dnsServers = effectiveDns,
        mtu = tunnelMtu,
      )
      val onInboundIpPacket = onTunnelReady(cfg) { ipPacket ->
        if (!running.get()) return@onTunnelReady
        val activeFd = fdLocal ?: return@onTunnelReady
        synchronized(tunWriteLock) {
          try {
            Os.write(activeFd, ipPacket, 0, ipPacket.size)
            if (loggedFirstTx.compareAndSet(false, true)) {
              LogStore.d(TAG, "First TUN TX packet (${ipPacket.size}B, ${formatIpPacketSummary(ipPacket)})")
            }
          } catch (e: Exception) {
            if (running.get()) {
              LogStore.w(TAG, "TUN write error: ${e.message}")
            }
          }
        }
      }

      val reader = Thread {
        val buf = ByteArray(32 * 1024)
        while (running.get()) {
          val n = try {
            Os.read(fdForApp, buf, 0, buf.size)
          } catch (e: Exception) {
            if (running.get()) {
              LogStore.w(TAG, "TUN read error: ${e.message}")
            }
            break
          }
          if (n <= 0) break
          val pkt = buf.copyOfRange(0, n)
          if (loggedFirstRx.compareAndSet(false, true)) {
            LogStore.d(TAG, "First TUN RX packet (${n}B, ${formatIpPacketSummary(pkt)})")
          }
          onInboundIpPacket(pkt)
        }
      }.apply {
        isDaemon = true
        name = "IcsOpenVPN-TunRead"
      }
      tunReaderThread = reader
      reader.start()
      true
    } catch (e: Exception) {
      LogStore.e(TAG, "OPENTUN socketpair failed: ${e.message}")
      runCatching { Os.close(fdForOpenVpn) }
      runCatching { Os.close(fdForApp) }
      false
    }
  }

  private fun sendMgmtCommand(cmd: String) {
    val out = mgmtOut ?: return
    synchronized(out) {
      runCatching {
        out.write(cmd.toByteArray(Charsets.UTF_8))
        out.flush()
      }
    }
  }

  private fun cleanupResources() {
    fdLocal?.let { runCatching { Os.close(it) } }
    fdLocal = null
    while (fdQueue.isNotEmpty()) {
      fdQueue.pollFirst()?.let { runCatching { Os.close(it) } }
    }
    runCatching { mgmtSocket?.close() }
    mgmtSocket = null
    mgmtOut = null
    runCatching { serverSocket?.close() }
    serverSocket = null
    runCatching { serverLocalSocket?.close() }
    serverLocalSocket = null
    runCatching {
      process?.destroy()
      Thread.sleep(100)
      if (process?.isAlive == true) {
        process?.destroyForcibly()
      }
    }
    runCatching { tunReaderThread?.interrupt() }
    runCatching { stdoutThread?.interrupt() }
    runCatching { cacheConfigFile.delete() }
    runCatching { mgmtSocketFile.delete() }
  }

  companion object {
    private const val TAG = "OpenVPN"
    private const val DEFAULT_TUNNEL_IP = "10.8.0.2"

    private val stripDirectives = setOf(
      "management",
      "management-client",
      "management-hold",
      "management-query-passwords",
      "management-query-proxy",
      "daemon",
      "user",
      "group",
      "chroot",
      "log",
      "log-append",
      "ifconfig-noexec",
      "route-noexec",
      "machine-readable-output",
      "allow-recursive-routing",
      "mute",
    )

    fun sanitizeConfig(rawConfig: String, mgmtSocketPath: String): String {
      val lines = rawConfig.replace("\r\n", "\n").replace("\r", "\n").split("\n")
      val out = StringBuilder()
      var insideXml = false
      var hasDataCiphers = false
      var hasDataCiphersFallback = false
      var hasTlsCertProfile = false
      var hasProviders = false
      var foundCipher: String? = null
      var foundDataCiphers: String? = null

      for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.startsWith("<") && trimmed.endsWith(">") && !trimmed.startsWith("</")) {
          insideXml = true
          out.append(line).append('\n')
          continue
        }
        if (trimmed.startsWith("</") && trimmed.endsWith(">")) {
          insideXml = false
          out.append(line).append('\n')
          continue
        }
        if (insideXml) {
          out.append(line).append('\n')
          continue
        }

        val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val first = tokens.firstOrNull()?.lowercase().orEmpty()
        when {
          first in stripDirectives -> Unit
          first == "auth-user-pass" -> out.append("auth-user-pass\n")
          else -> {
            when (first) {
              "data-ciphers" -> {
                hasDataCiphers = true
                foundDataCiphers = tokens.getOrNull(1)?.uppercase()
              }
              "data-ciphers-fallback" -> hasDataCiphersFallback = true
              "cipher" -> if (tokens.size >= 2) foundCipher = tokens[1].uppercase()
              "tls-cert-profile" -> hasTlsCertProfile = true
              "providers" -> hasProviders = true
            }
            out.append(line).append('\n')
          }
        }
      }

      out.append("\n# Managed by OpenVPN SOCKS5\n")
      out.append("management ").append(mgmtSocketPath).append(" unix\n")
      out.append("management-client\n")
      out.append("management-query-passwords\n")
      out.append("management-hold\n")
      out.append("allow-recursive-routing\n")
      out.append("mute 0\n")

      val defaultCiphers = mutableListOf(
        "AES-256-GCM",
        "AES-128-GCM",
        "CHACHA20-POLY1305",
        "AES-256-CBC",
        "AES-128-CBC",
      )
      if (!hasDataCiphers) {
        if (foundCipher != null && !defaultCiphers.contains(foundCipher)) {
          defaultCiphers.add(foundCipher!!)
        }
        out.append("data-ciphers ").append(defaultCiphers.joinToString(":")).append('\n')
      }
      if (!hasDataCiphersFallback && foundCipher != null) {
        out.append("data-ciphers-fallback ").append(foundCipher).append('\n')
      }
      val effectiveCiphers = foundDataCiphers ?: defaultCiphers.joinToString(":")
      val needsLegacy = listOf("BF-CBC", "DES", "CAST5").any { alg ->
        effectiveCiphers.contains(alg) || (foundCipher?.contains(alg) == true)
      }
      if (!hasProviders && needsLegacy) {
        out.append("providers legacy default\n")
      }
      if (!hasTlsCertProfile) {
        out.append("tls-cert-profile insecure\n")
      }

      return out.toString()
    }

    fun parsePushReply(logMessage: String): PushReplyParams? {
      val idx = logMessage.indexOf("PUSH_REPLY,")
      if (idx < 0) return null
      var body = logMessage.substring(idx)
      val closingQuote = body.indexOf('\'')
      if (closingQuote >= 0) {
        body = body.substring(0, closingQuote)
      }
      var localIp: String? = null
      val dns = mutableListOf<String>()
      for (part in body.split(',')) {
        val tokens = part.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size >= 2 && tokens[0].equals("ifconfig", ignoreCase = true)) {
          localIp = tokens[1]
        } else if (tokens.size >= 3 &&
          tokens[0].equals("dhcp-option", ignoreCase = true) &&
          tokens[1].equals("DNS", ignoreCase = true)
        ) {
          val addr = tokens[2]
          if (!dns.contains(addr)) {
            dns.add(addr)
          }
        }
      }
      return PushReplyParams(localIp = localIp, dnsServers = dns)
    }

    private fun formatIpPacketSummary(pkt: ByteArray): String {
      if (pkt.size < 20) return "non-IPv4/short"
      val version = (pkt[0].toInt() and 0xF0) ushr 4
      if (version != 4) return "non-IPv4/short"
      val proto = pkt[9].toInt() and 0xFF
      val src = "${pkt[12].toInt() and 0xFF}.${pkt[13].toInt() and 0xFF}.${pkt[14].toInt() and 0xFF}.${pkt[15].toInt() and 0xFF}"
      val dst = "${pkt[16].toInt() and 0xFF}.${pkt[17].toInt() and 0xFF}.${pkt[18].toInt() and 0xFF}.${pkt[19].toInt() and 0xFF}"
      return "v4 proto=$proto $src->$dst"
    }

    private fun escapeMgmtString(value: String): String =
      value.replace("\\", "\\\\").replace("\"", "\\\"")
  }
}
