package com.socksgate.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.socksgate.R
import com.socksgate.data.LogStore
import com.socksgate.data.SplitTunnelMode
import com.socksgate.data.SplitTunnelSettings
import com.socksgate.data.resolveVpnAppFilter
import java.io.FileInputStream
import java.io.FileOutputStream

class TunnelVpnService : VpnService() {
  private var vpnInterface: ParcelFileDescriptor? = null
  private var bridge: Tun2SocksBridge? = null
  private var bridgeThread: Thread? = null

  override fun onCreate() {
    super.onCreate()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(NotificationManager::class.java)
      nm?.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "VPN Mode Tunnel", NotificationManager.IMPORTANCE_LOW)
      )
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopTunnel()
        return START_NOT_STICKY
      }
      ACTION_START -> {
        val socksHost = intent.getStringExtra(EXTRA_SOCKS_HOST) ?: "127.0.0.1"
        val socksPort = intent.getIntExtra(EXTRA_SOCKS_PORT, 10810)
        val socksUsername = intent.getStringExtra(EXTRA_SOCKS_USERNAME) ?: ""
        val socksPassword = intent.getStringExtra(EXTRA_SOCKS_PASSWORD) ?: ""
        val splitMode = SplitTunnelMode.fromId(intent.getStringExtra(EXTRA_SPLIT_MODE))
        val splitPackages = intent.getStringArrayListExtra(EXTRA_SPLIT_PACKAGES)?.toSet() ?: emptySet()
        startTunnel(socksHost, socksPort, socksUsername, socksPassword, splitMode, splitPackages)
        return START_STICKY
      }
      else -> return START_NOT_STICKY
    }
  }

  override fun onRevoke() {
    LogStore.w(TAG, "System revoked VPN Mode permission")
    stopTunnel()
    super.onRevoke()
  }

  override fun onDestroy() {
    stopTunnel()
    super.onDestroy()
  }

  private fun startTunnel(
    socksHost: String,
    socksPort: Int,
    socksUsername: String,
    socksPassword: String,
    splitMode: SplitTunnelMode,
    splitPackages: Set<String>,
  ) {
    stopResources()
    val notification = buildNotification("Device VPN active via $socksHost:$socksPort")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }

    val builder = Builder()
      .setSession("SocksGate VPN")
      .setMtu(1400)
      .addAddress("10.233.0.1", 24)
      .addRoute("0.0.0.0", 0)
      .addDnsServer("1.1.1.1")

    val filter = resolveVpnAppFilter(
      settings = SplitTunnelSettings(mode = splitMode, selectedPackages = splitPackages),
      selfPackage = packageName,
    )
    if (filter.allowedPackages.isNotEmpty()) {
      var appliedCount = 0
      for (pkg in filter.allowedPackages) {
        runCatching {
          builder.addAllowedApplication(pkg)
          appliedCount++
        }
      }
      if (appliedCount == 0) {
        LogStore.w(TAG, "No selected split-tunnel apps could be applied; routing all apps except self")
        runCatching { builder.addDisallowedApplication(packageName) }
      } else {
        LogStore.i(TAG, "Split tunneling INCLUDE active for $appliedCount app(s)")
      }
    } else {
      var excludedCount = 0
      for (pkg in filter.disallowedPackages) {
        runCatching {
          builder.addDisallowedApplication(pkg)
          if (pkg != packageName) excludedCount++
        }
      }
      if (splitMode == SplitTunnelMode.EXCLUDE && excludedCount > 0) {
        LogStore.i(TAG, "Split tunneling EXCLUDE active for $excludedCount app(s)")
      } else if (splitMode == SplitTunnelMode.INCLUDE) {
        LogStore.w(TAG, "Split tunneling INCLUDE has no apps selected; routing all apps except self")
      }
    }

    val pfd = builder.establish()

    if (pfd == null) {
      LogStore.e(TAG, "VpnService.Builder.establish() returned null")
      stopTunnel()
      return
    }
    vpnInterface = pfd

    val b = Tun2SocksBridge(
      tunIn = FileInputStream(pfd.fileDescriptor),
      tunOut = FileOutputStream(pfd.fileDescriptor),
      socksHost = socksHost,
      socksPort = socksPort,
      mtu = 1400,
      socksUsername = socksUsername,
      socksPassword = socksPassword,
    )
    bridge = b
    bridgeThread = Thread({
      LogStore.i(TAG, "Device VPN Mode started -> socks5://$socksHost:$socksPort")
      b.runBlocking()
    }, "TunnelVpn-Bridge").apply {
      isDaemon = true
      start()
    }
  }

  private fun stopTunnel() {
    stopResources()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } else {
      @Suppress("DEPRECATION")
      stopForeground(true)
    }
    stopSelf()
  }

  private fun stopResources() {
    runCatching { bridge?.stop() }
    bridge = null
    runCatching { bridgeThread?.interrupt() }
    bridgeThread = null
    runCatching { vpnInterface?.close() }
    vpnInterface = null
  }

  private fun buildNotification(text: String): Notification {
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(this, CHANNEL_ID)
    } else {
      @Suppress("DEPRECATION")
      Notification.Builder(this)
    }
    return builder
      .setContentTitle("SocksGate (VPN Mode)")
      .setContentText(text)
      .setSmallIcon(R.drawable.ic_vpn)
      .setOngoing(true)
      .build()
  }

  companion object {
    private const val TAG = "VpnMode"
    private const val CHANNEL_ID = "ovpn_vpn_mode_channel"
    private const val NOTIFICATION_ID = 102

    const val ACTION_START = "com.socksgate.VPN_MODE_START"
    const val ACTION_STOP = "com.socksgate.VPN_MODE_STOP"
    private const val EXTRA_SOCKS_HOST = "extra_socks_host"
    private const val EXTRA_SOCKS_PORT = "extra_socks_port"
    private const val EXTRA_SOCKS_USERNAME = "extra_socks_username"
    private const val EXTRA_SOCKS_PASSWORD = "extra_socks_password"
    private const val EXTRA_SPLIT_MODE = "extra_split_mode"
    private const val EXTRA_SPLIT_PACKAGES = "extra_split_packages"

    fun createStartIntent(
      context: Context,
      socksHost: String,
      socksPort: Int,
      socksUsername: String = "",
      socksPassword: String = "",
      splitMode: SplitTunnelMode = SplitTunnelMode.OFF,
      splitPackages: Set<String> = emptySet(),
    ): Intent =
      Intent(context, TunnelVpnService::class.java).apply {
        action = ACTION_START
        putExtra(EXTRA_SOCKS_HOST, socksHost)
        putExtra(EXTRA_SOCKS_PORT, socksPort)
        putExtra(EXTRA_SOCKS_USERNAME, socksUsername)
        putExtra(EXTRA_SOCKS_PASSWORD, socksPassword)
        putExtra(EXTRA_SPLIT_MODE, splitMode.id)
        putStringArrayListExtra(EXTRA_SPLIT_PACKAGES, ArrayList(splitPackages))
      }

    fun createStopIntent(context: Context): Intent =
      Intent(context, TunnelVpnService::class.java).apply {
        action = ACTION_STOP
      }
  }
}
