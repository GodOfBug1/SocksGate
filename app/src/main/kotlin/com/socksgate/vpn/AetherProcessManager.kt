package com.socksgate.vpn

import android.content.Context
import com.socksgate.data.AetherSettings
import com.socksgate.data.LogStore
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class AetherProcessManager(private val context: Context) {
  private val running = AtomicBoolean(false)
  private var process: Process? = null
  private var readerThread: Thread? = null
  private var monitorThread: Thread? = null

  fun binaryPath(): File = File(context.applicationInfo.nativeLibraryDir, "libaether.so")

  fun psiphonBinaryPath(): File = File(context.applicationInfo.nativeLibraryDir, "libpsiphon.so")

  fun aetherDir(): File = File(context.filesDir, "aether").apply { mkdirs() }

  fun start(
    settings: AetherSettings,
    upstreamSocksPort: Int?,
    bindAddress: String,
    bindPort: Int,
    onStageUpdate: (String) -> Unit = {},
    onReady: () -> Unit,
    onExited: (String?) -> Unit,
  ) {
    if (!running.compareAndSet(false, true)) return
    val bin = binaryPath()
    if (!bin.exists()) {
      running.set(false)
      onExited("Aether binary missing at ${bin.absolutePath}")
      return
    }
    if (!bin.canExecute()) {
      runCatching { bin.setExecutable(true, true) }
    }

    val dir = aetherDir()
    val psiphonMode = settings.psiphonMode.lowercase().ifBlank { "off" }
    val handshakeViaTrimmed = settings.handshakeVia.trim()
    val handshakeNeedsPsiphon = handshakeViaTrimmed.isNotEmpty() &&
      !handshakeViaTrimmed.contains("://") &&
      !settings.useHttp2 &&
      psiphonMode != "reverse" &&
      settings.protocol.lowercase() in listOf("masque", "mim", "gool")
    var psiphonBinPath: String? = null
    var psiphonConfigPath: String? = null
    var internalBindPort: Int? = null

    if (psiphonMode != "off" || handshakeNeedsPsiphon) {
      val pBin = psiphonBinaryPath()
      if (!pBin.exists()) {
        running.set(false)
        onExited("Psiphon binary missing at ${pBin.absolutePath}")
        return
      }
      if (!pBin.canExecute()) {
        runCatching { pBin.setExecutable(true, true) }
      }
      psiphonBinPath = pBin.absolutePath
      File(dir, "psiphon").mkdirs()

      if (psiphonMode != "off" && settings.psiphonConfigJson.isNotBlank()) {
        val customCfg = File(dir, "psiphon-custom.json")
        customCfg.writeText(settings.psiphonConfigJson)
        psiphonConfigPath = customCfg.absolutePath
      }

      if (psiphonMode == "chain" || psiphonMode == "reverse") {
        internalBindPort = runCatching { allocateLoopbackPort() }.getOrNull()
      }
    }

    val args = buildArgs(
      binaryPath = bin.absolutePath,
      aetherDir = dir,
      settings = settings,
      upstreamSocksPort = upstreamSocksPort,
      bindAddress = bindAddress,
      bindPort = bindPort,
      psiphonBinaryPath = psiphonBinPath,
      psiphonConfigPath = psiphonConfigPath,
      internalBindPort = internalBindPort,
    )
    LogStore.i(TAG, "Launching Aether: ${args.drop(1).joinToString(" ")}")

    val proc = try {
      ProcessBuilder(args)
        .directory(dir)
        .redirectErrorStream(true)
        .apply {
          environment()["HOME"] = dir.absolutePath
          environment()["AETHER_LOG_LEVEL"] = "info"
        }
        .start()
    } catch (e: Exception) {
      running.set(false)
      onExited("Failed to start Aether: ${e.message}")
      return
    }
    process = proc

    val expectsPsiphonReady = psiphonMode == "chain" || psiphonMode == "only"
    val aetherServingLogSeen = AtomicBoolean(false)

    val outThread = Thread {
      try {
        proc.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            if (line.isNotBlank()) {
              LogStore.i(TAG, line)
              val lower = line.lowercase()
              if (expectsPsiphonReady) {
                if (lower.contains("psiphon is ready on") || lower.contains("psiphon is ready;")) {
                  aetherServingLogSeen.set(true)
                }
              } else {
                if (lower.contains("socks5 server listening on") || lower.contains("exposing socks5")) {
                  aetherServingLogSeen.set(true)
                }
              }
              when {
                lower.contains("cdn fronting scan") || lower.contains("unexpected status code: 400") -> {
                  onStageUpdate("Aether: Psiphon scanning CDN edges...")
                }
                lower.contains("psiphon reached a server") -> {
                  onStageUpdate("Aether: Psiphon connected...")
                }
                lower.contains("[handoff]") -> {
                  onStageUpdate("Aether: handshaking via helper...")
                }
                lower.contains("through the nat64") || lower.contains("nat64") -> {
                  onStageUpdate("Aether: connecting gool via NAT64...")
                }
                lower.contains("starting psiphon") -> {
                  onStageUpdate("Aether: starting Psiphon...")
                }
                lower.contains("validating") || lower.contains("data-plane") -> {
                  onStageUpdate("Aether: validating WARP tunnel...")
                }
                lower.contains("scan") || lower.contains("probing") || lower.contains("candidate") -> {
                  onStageUpdate("Aether: scanning endpoints...")
                }
                lower.contains("register") || lower.contains("provisioning") -> {
                  onStageUpdate("Aether: registering WARP device...")
                }
                lower.contains("masque") || lower.contains("connecting") -> {
                  onStageUpdate("Aether: connecting MASQUE...")
                }
              }
            }
          }
        }
      } catch (_: Exception) {
        // Stream closed
      }
    }.apply {
      isDaemon = true
      name = "Aether-Output"
    }
    readerThread = outThread
    outThread.start()

    val pollHost = if (bindAddress == "0.0.0.0" || bindAddress == "::") "127.0.0.1" else bindAddress
    val timeoutMs = if (psiphonMode != "off" || handshakeNeedsPsiphon) 180_000L else 90_000L
    val monThread = Thread {
      var readySignaled = false
      val deadline = System.currentTimeMillis() + timeoutMs
      while (running.get() && proc.isAlive) {
        if (!readySignaled) {
          val listening = aetherServingLogSeen.get() && verifySocks5Handshake(pollHost, bindPort)
          if (listening) {
            readySignaled = true
            LogStore.i(TAG, "Aether SOCKS5 proxy verified on $bindAddress:$bindPort")
            onReady()
          } else if (System.currentTimeMillis() > deadline) {
            LogStore.e(TAG, "Timed out waiting for Aether SOCKS5 proxy to become ready on $bindAddress:$bindPort")
            stop()
            onExited("Timed out waiting for Aether core startup")
            return@Thread
          }
        }
        try {
          Thread.sleep(300)
        } catch (_: InterruptedException) {
          break
        }
      }

      if (running.get()) {
        val code = runCatching { proc.waitFor() }.getOrDefault(-1)
        running.set(false)
        val msg = if (!readySignaled) {
          "Aether exited before becoming ready (code $code)"
        } else {
          "Aether core exited unexpectedly (code $code)"
        }
        LogStore.e(TAG, msg)
        onExited(msg)
      }
    }.apply {
      isDaemon = true
      name = "Aether-Monitor"
    }
    monitorThread = monThread
    monThread.start()
  }

  private fun allocateLoopbackPort(): Int =
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

  private fun verifySocks5Handshake(host: String, port: Int): Boolean = runCatching {
    Socket().use { s ->
      s.connect(InetSocketAddress(host, port), 1_500)
      s.soTimeout = 1_500
      val out = s.getOutputStream()
      out.write(byteArrayOf(0x05, 0x01, 0x00))
      out.flush()
      val inp = s.getInputStream()
      val b1 = inp.read()
      val b2 = inp.read()
      b1 == 0x05 && b2 == 0x00
    }
  }.getOrDefault(false)

  fun registerMasqueIdentity(
    settings: AetherSettings,
    upstreamSocksPort: Int? = null,
  ): Result<String> {
    val bin = binaryPath()
    if (!bin.exists()) {
      return Result.failure(IllegalStateException("Aether binary missing at ${bin.absolutePath}"))
    }
    if (!bin.canExecute()) {
      runCatching { bin.setExecutable(true, true) }
    }
    val dir = aetherDir()
    val masqueConfig = File(dir, "aether-masque.toml")
    val args = mutableListOf(
      bin.absolutePath,
      "--register",
      "masque",
      "--masque-config",
      masqueConfig.absolutePath,
    )
    if (upstreamSocksPort != null) {
      args += listOf("--upstream", "socks5://127.0.0.1:$upstreamSocksPort")
    }
    if (settings.apiAddress.isNotBlank()) {
      args += listOf("--api-address", settings.apiAddress.trim())
    }
    if (settings.apiHost.isNotBlank()) {
      args += listOf("--api-host", settings.apiHost.trim())
    }

    return runCatching {
      LogStore.i(TAG, "Registering WARP MASQUE identity via Aether...")
      val proc = ProcessBuilder(args)
        .directory(dir)
        .redirectErrorStream(true)
        .apply { environment()["HOME"] = dir.absolutePath }
        .start()
      val output = proc.inputStream.bufferedReader().readText()
      output.lines().filter { it.isNotBlank() }.forEach { LogStore.i(TAG, it) }
      val exit = proc.waitFor()
      if (exit != 0) {
        throw IllegalStateException("Aether registration exited with code $exit")
      }
      parseDeviceId(masqueConfig)
    }
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    runCatching { monitorThread?.interrupt() }
    monitorThread = null
    runCatching {
      process?.destroy()
      Thread.sleep(100)
      if (process?.isAlive == true) {
        process?.destroyForcibly()
      }
    }
    process = null
    runCatching { readerThread?.interrupt() }
    readerThread = null
    LogStore.i(TAG, "Aether core stopped")
  }

  companion object {
    private const val TAG = "Aether"

    fun buildArgs(
      binaryPath: String,
      aetherDir: File,
      settings: AetherSettings,
      upstreamSocksPort: Int?,
      bindAddress: String,
      bindPort: Int,
      psiphonBinaryPath: String? = null,
      psiphonConfigPath: String? = null,
      internalBindPort: Int? = null,
    ): List<String> {
      val args = mutableListOf(binaryPath)
      val wgConfig = File(aetherDir, "aether.toml")
      val masqueConfig = File(aetherDir, "aether-masque.toml")
      val psiphonMode = settings.psiphonMode.lowercase().ifBlank { "off" }

      if (psiphonMode == "only") {
        args += "--psiphon-only"
        if (upstreamSocksPort != null) {
          args += listOf("--upstream", "socks5://127.0.0.1:$upstreamSocksPort")
        }
        args += listOf("--bind", "$bindAddress:$bindPort")
        appendPsiphonArgs(args, aetherDir, settings, psiphonBinaryPath, psiphonConfigPath)
        return args
      }

      var proto = settings.protocol.lowercase()
      if (psiphonMode == "reverse" && (proto == "wg" || proto == "gool-classic")) {
        // Psiphon carries TCP only; --wg and --gool-classic require UDP, so reverse mode uses MASQUE over HTTP/2
        proto = "masque"
      }
      when (proto) {
        "mim" -> args += "--mim"
        "gool" -> args += "--gool"
        "gool-classic" -> args += "--gool-classic"
        "wg" -> args += "--wg"
        else -> args += "--masque"
      }

      val handshakeViaVal = settings.handshakeVia.trim()
      val supportsHttp3Carrier = proto == "masque" || proto == "mim" || proto == "gool"
      val useHandshakeVia = handshakeViaVal.isNotEmpty() &&
        supportsHttp3Carrier &&
        !settings.useHttp2 &&
        psiphonMode != "reverse"
      val forceHttp2 = if (useHandshakeVia) {
        false
      } else {
        settings.useHttp2 || upstreamSocksPort != null || psiphonMode == "reverse"
      }
      if (forceHttp2 && supportsHttp3Carrier) {
        args += "--h2"
      }

      if (upstreamSocksPort != null) {
        args += listOf("--upstream", "socks5://127.0.0.1:$upstreamSocksPort")
      }

      if (useHandshakeVia) {
        args += "--h3"
        args += listOf("--handshake-via", handshakeViaVal)
        if (psiphonMode == "off" && !handshakeViaVal.contains("://")) {
          args += listOf("--psiphon-dir", File(aetherDir, "psiphon").absolutePath)
          if (!psiphonBinaryPath.isNullOrBlank()) {
            args += listOf("--psiphon-bin", psiphonBinaryPath)
          }
        }
      }

      when (psiphonMode) {
        "chain" -> {
          val warpPort = internalBindPort ?: 1819
          args += listOf("--bind", "127.0.0.1:$warpPort")
          args += "--psiphon"
          args += listOf("--psiphon-bind", "$bindAddress:$bindPort")
          appendPsiphonArgs(args, aetherDir, settings, psiphonBinaryPath, psiphonConfigPath)
        }
        "reverse" -> {
          val psiphonInnerPort = internalBindPort ?: 1821
          args += listOf("--bind", "$bindAddress:$bindPort")
          args += "--psiphon-reverse"
          args += listOf("--psiphon-bind", "127.0.0.1:$psiphonInnerPort")
          appendPsiphonArgs(args, aetherDir, settings, psiphonBinaryPath, psiphonConfigPath)
        }
        else -> {
          args += listOf("--bind", "$bindAddress:$bindPort")
        }
      }

      args += listOf("--config", wgConfig.absolutePath)
      args += listOf("--masque-config", masqueConfig.absolutePath)
      args += listOf("--scan", settings.scanMode.ifBlank { "balanced" })
      args += listOf("--noize", settings.noizeProfile.ifBlank { "balanced" })

      if (settings.peerEndpoint.isNotBlank()) {
        args += listOf("--peer", settings.peerEndpoint.trim())
      }
      if (proto == "gool") {
        val nat64Val = settings.nat64.trim()
        if (nat64Val.isNotEmpty() && !nat64Val.equals("auto", ignoreCase = true)) {
          args += listOf("--nat64", if (nat64Val.equals("off", ignoreCase = true)) "off" else nat64Val)
        }
        if (settings.goolPeer.isNotBlank()) {
          args += listOf("--gool-peer", settings.goolPeer.trim())
        }
      }
      if (settings.exitLoc.isNotBlank()) {
        args += listOf("--exit-loc", settings.exitLoc.trim())
      }
      val openerVal = settings.opener.trim().lowercase()
      if (!forceHttp2 && supportsHttp3Carrier && openerVal in listOf("stun", "quic-v2", "off")) {
        args += listOf("--opener", openerVal)
      }
      if (settings.insecure) {
        args += "--insecure"
      }
      if (settings.masqueSni.isNotBlank()) {
        args += listOf("--masque-sni", settings.masqueSni.trim())
      }
      if (settings.fragment) {
        args += "--fragment"
      }
      if (settings.echMode.isNotBlank()) {
        args += listOf("--ech", settings.echMode.trim())
      }
      if (settings.dnsServers.isNotBlank()) {
        args += listOf("--dns", settings.dnsServers.trim())
      }
      if (settings.apiAddress.isNotBlank()) {
        args += listOf("--api-address", settings.apiAddress.trim())
      }
      if (settings.apiHost.isNotBlank()) {
        args += listOf("--api-host", settings.apiHost.trim())
      }
      if (settings.quickReconnect) {
        args += "--quick-reconnect"
      }

      return args
    }

    private fun appendPsiphonArgs(
      args: MutableList<String>,
      aetherDir: File,
      settings: AetherSettings,
      psiphonBinaryPath: String?,
      psiphonConfigPath: String?,
    ) {
      args += listOf("--psiphon-dir", File(aetherDir, "psiphon").absolutePath)
      if (!psiphonBinaryPath.isNullOrBlank()) {
        args += listOf("--psiphon-bin", psiphonBinaryPath)
      }
      val shape = settings.psiphonShape.lowercase().trim()
      if (shape == "cdn" || shape == "direct") {
        args += listOf("--psiphon-mode", shape)
      }
      if (settings.psiphonRegion.isNotBlank()) {
        args += listOf("--psiphon-region", settings.psiphonRegion.trim().uppercase())
      }
      if (settings.psiphonHttpBind.isNotBlank()) {
        args += listOf("--psiphon-http", settings.psiphonHttpBind.trim())
      }
      if (!psiphonConfigPath.isNullOrBlank()) {
        args += listOf("--psiphon-config", psiphonConfigPath)
      }
      if (settings.psiphonCdnIps.isNotBlank()) {
        args += listOf("--psiphon-cdn-ips", settings.psiphonCdnIps.trim())
      }
      if (settings.psiphonCdnSni.isNotBlank()) {
        args += listOf("--psiphon-cdn-sni", settings.psiphonCdnSni.trim())
      }
      if (settings.psiphonCdnSets.isNotBlank()) {
        args += listOf("--psiphon-cdn-sets", settings.psiphonCdnSets.trim())
      }
    }

    private fun parseDeviceId(configFile: File): String {
      if (!configFile.exists()) return "registered"
      val line = configFile.readLines().firstOrNull { it.trim().startsWith("device_id") } ?: return "registered"
      return line.substringAfter('=', "").trim().trim('"').ifEmpty { "registered" }
    }
  }
}
