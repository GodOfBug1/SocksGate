package com.example.firstandroidapp.vpn

import android.content.Context
import com.example.firstandroidapp.data.AetherSettings
import com.example.firstandroidapp.data.LogStore
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class AetherProcessManager(private val context: Context) {
  private val running = AtomicBoolean(false)
  private var process: Process? = null
  private var readerThread: Thread? = null
  private var monitorThread: Thread? = null

  fun binaryPath(): File = File(context.applicationInfo.nativeLibraryDir, "libaether.so")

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
    val args = buildArgs(
      binaryPath = bin.absolutePath,
      aetherDir = dir,
      settings = settings,
      upstreamSocksPort = upstreamSocksPort,
      bindAddress = bindAddress,
      bindPort = bindPort,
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

    val aetherServingLogSeen = AtomicBoolean(false)

    val outThread = Thread {
      try {
        proc.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            if (line.isNotBlank()) {
              LogStore.i(TAG, line)
              val lower = line.lowercase()
              when {
                lower.contains("socks5 server listening on") || lower.contains("exposing socks5") -> {
                  aetherServingLogSeen.set(true)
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
    val monThread = Thread {
      var readySignaled = false
      val deadline = System.currentTimeMillis() + 90_000L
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
    ): List<String> {
      val args = mutableListOf(binaryPath)
      val wgConfig = File(aetherDir, "aether.toml")
      val masqueConfig = File(aetherDir, "aether-masque.toml")

      val proto = settings.protocol.lowercase()
      when (proto) {
        "mim" -> args += "--mim"
        "gool" -> args += "--gool"
        "wg" -> args += "--wg"
        else -> args += "--masque"
      }

      if ((settings.useHttp2 || upstreamSocksPort != null) && (proto == "masque" || proto == "mim")) {
        args += "--h2"
      }

      if (upstreamSocksPort != null) {
        args += listOf("--upstream", "socks5://127.0.0.1:$upstreamSocksPort")
      }

      args += listOf("--bind", "$bindAddress:$bindPort")
      args += listOf("--config", wgConfig.absolutePath)
      args += listOf("--masque-config", masqueConfig.absolutePath)
      args += listOf("--scan", settings.scanMode.ifBlank { "balanced" })
      args += listOf("--noize", settings.noizeProfile.ifBlank { "balanced" })

      if (settings.peerEndpoint.isNotBlank()) {
        args += listOf("--peer", settings.peerEndpoint.trim())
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

    private fun parseDeviceId(configFile: File): String {
      if (!configFile.exists()) return "registered"
      val line = configFile.readLines().firstOrNull { it.trim().startsWith("device_id") } ?: return "registered"
      return line.substringAfter('=', "").trim().trim('"').ifEmpty { "registered" }
    }
  }
}
