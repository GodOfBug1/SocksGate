package com.socksgate.vpn

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import com.socksgate.data.LogLevel
import com.socksgate.data.LogStore
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.atomic.AtomicBoolean

class NetstackProcessManager(private val context: Context) {
  private val running = AtomicBoolean(false)
  private var process: Process? = null
  private var readerThread: Thread? = null
  private var monitorThread: Thread? = null
  private var pendingTunFd: FileDescriptor? = null

  private val ctlSockFile = File(context.cacheDir, "netstack_ctl.sock")

  fun binaryPath(): File = File(context.applicationInfo.nativeLibraryDir, "libnetstack.so")

  fun start(
    tunnelConfig: TunnelConfig,
    tunFd: FileDescriptor,
    listenAddress: String,
    listenPort: Int,
    username: String = "",
    password: String = "",
    onReady: (boundPort: Int) -> Unit,
    onExited: (String?) -> Unit,
  ) {
    if (!running.compareAndSet(false, true)) {
      runCatching { Os.close(tunFd) }
      return
    }
    val bin = binaryPath()
    if (!bin.exists()) {
      running.set(false)
      runCatching { Os.close(tunFd) }
      onExited("Netstack binary missing at ${bin.absolutePath}")
      return
    }
    if (!bin.canExecute()) {
      runCatching { bin.setExecutable(true, true) }
    }

    runCatching { ctlSockFile.delete() }
    pendingTunFd = tunFd

    val args = buildArgs(
      binaryPath = bin.absolutePath,
      ctlSockPath = ctlSockFile.absolutePath,
      listenAddress = listenAddress,
      listenPort = listenPort,
      tunnelConfig = tunnelConfig,
    )
    LogStore.i(TAG, "Launching gVisor netstack: ${args.drop(1).joinToString(" ")}")

    val proc = try {
      ProcessBuilder(args)
        .redirectErrorStream(true)
        .apply {
          environment()["SOCKSGATE_USER"] = username
          environment()["SOCKSGATE_PASS"] = password
        }
        .start()
    } catch (e: Exception) {
      running.set(false)
      closePendingFd()
      onExited("Failed to start gVisor netstack: ${e.message}")
      return
    }
    process = proc

    val readyPort = AtomicBoolean(false)

    val outThread = Thread {
      try {
        proc.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach

            when {
              trimmed.startsWith("CTL_READY") -> {
                sendTunFdOverUnixSocket(ctlSockFile.absolutePath)
              }
              trimmed.startsWith("READY ") -> {
                val endpoint = trimmed.removePrefix("READY ").trim()
                val boundPort = endpoint.substringAfterLast(':').toIntOrNull() ?: listenPort
                if (readyPort.compareAndSet(false, true)) {
                  LogStore.i(TAG, "SOCKS5 proxy listening on $listenAddress:$boundPort (gVisor netstack)")
                  onReady(boundPort)
                }
              }
              trimmed.startsWith("STATS ") -> {
                val parts = trimmed.split(' ')
                if (parts.size >= 4) {
                  val active = parts[1].toIntOrNull() ?: 0
                  val deltaIn = parts[2].toLongOrNull() ?: 0L
                  val deltaOut = parts[3].toLongOrNull() ?: 0L
                  EngineStateHolder.update { it.copy(activeConnections = active) }
                  if (deltaIn > 0L || deltaOut > 0L) {
                    EngineStateHolder.addTraffic(deltaIn, deltaOut)
                  }
                }
              }
              trimmed.startsWith("DEBUG ") -> {
                LogStore.append(LogLevel.DEBUG, TAG, trimmed.removePrefix("DEBUG "))
              }
              trimmed.startsWith("WARN ") -> {
                LogStore.append(LogLevel.WARN, TAG, trimmed.removePrefix("WARN "))
              }
              trimmed.startsWith("ERROR ") -> {
                LogStore.append(LogLevel.ERROR, TAG, trimmed.removePrefix("ERROR "))
              }
              else -> {
                LogStore.i(TAG, trimmed)
              }
            }
          }
        }
      } catch (_: Exception) {
        // Stream closed
      }
    }.apply {
      isDaemon = true
      name = "Netstack-Output"
    }
    readerThread = outThread
    outThread.start()

    val monThread = Thread {
      val code = runCatching { proc.waitFor() }.getOrDefault(-1)
      closePendingFd()
      if (running.compareAndSet(true, false)) {
        val msg = if (!readyPort.get()) {
          "gVisor netstack exited before becoming ready (code $code)"
        } else {
          "gVisor netstack exited unexpectedly (code $code)"
        }
        LogStore.e(TAG, msg)
        onExited(msg)
      }
    }.apply {
      isDaemon = true
      name = "Netstack-Monitor"
    }
    monitorThread = monThread
    monThread.start()
  }

  private fun sendTunFdOverUnixSocket(sockPath: String) {
    val fd = pendingTunFd ?: return
    try {
      LocalSocket().use { sock ->
        sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
        sock.setFileDescriptorsForSend(arrayOf(fd))
        sock.outputStream.write(byteArrayOf(0x01))
        sock.outputStream.flush()
        sock.setFileDescriptorsForSend(null)
      }
    } catch (e: Exception) {
      LogStore.e(TAG, "Failed passing TUN fd to netstack: ${e.message}")
    } finally {
      closePendingFd()
    }
  }

  private fun closePendingFd() {
    val fd = pendingTunFd
    pendingTunFd = null
    if (fd != null) {
      runCatching { Os.close(fd) }
    }
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) {
      closePendingFd()
      return
    }
    closePendingFd()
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
    runCatching { ctlSockFile.delete() }
    LogStore.i(TAG, "SOCKS5 proxy stopped")
  }

  companion object {
    private const val TAG = "NetStack"

    fun buildArgs(
      binaryPath: String,
      ctlSockPath: String,
      listenAddress: String,
      listenPort: Int,
      tunnelConfig: TunnelConfig,
    ): List<String> {
      val effectiveDns = tunnelConfig.dnsServers.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
      return listOf(
        binaryPath,
        "--ctl-sock",
        ctlSockPath,
        "--listen",
        "$listenAddress:$listenPort",
        "--ip",
        tunnelConfig.localIp,
        "--mtu",
        tunnelConfig.mtu.toString(),
        "--dns",
        effectiveDns.joinToString(","),
      )
    }
  }
}
