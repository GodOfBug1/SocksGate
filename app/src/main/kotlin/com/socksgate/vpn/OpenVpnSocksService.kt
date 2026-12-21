package com.socksgate.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.socksgate.MainActivity
import com.socksgate.R
import com.socksgate.data.AetherSettings
import com.socksgate.data.ConfigRepository
import com.socksgate.data.ConnectionMode
import com.socksgate.data.EngineState
import com.socksgate.data.LogStore
import com.socksgate.data.OvpnParser
import java.net.InetAddress
import java.net.ServerSocket

class OpenVpnSocksService : Service() {
  private var openVpnEngine: IcsOpenVpnEngine? = null
  private var netstackManager: NetstackProcessManager? = null
  private var authFrontendServer: Socks5ProxyServer? = null
  private var aetherManager: AetherProcessManager? = null
  private var activeProfileId: String? = null
  private var activeProfileName: String? = null
  private var listenAddress: String = "127.0.0.1"
  private var listenPort: Int = 10810
  private var socksUsername: String = ""
  private var socksPassword: String = ""
  private var vpnMode: Boolean = false
  private var aetherEnabled: Boolean = false
  private var connectionMode: ConnectionMode = ConnectionMode.OPENVPN_ONLY
  private var vpnServiceStarted: Boolean = false

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    ensureNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        LogStore.i(TAG, "Stopping OpenVPN & SOCKS5 engine")
        stopEngine(errorMessage = null)
        return START_NOT_STICKY
      }
      ACTION_START -> {
        connectionMode = ConnectionMode.fromId(
          intent.getStringExtra(EXTRA_CONNECTION_MODE),
          intent.getBooleanExtra(EXTRA_AETHER_ENABLED, false),
        )
        aetherEnabled = connectionMode != ConnectionMode.OPENVPN_ONLY
        val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
          ?: if (connectionMode == ConnectionMode.AETHER_ALONE) "aether_alone" else return START_NOT_STICKY
        val profileName = intent.getStringExtra(EXTRA_PROFILE_NAME)
          ?: if (connectionMode == ConnectionMode.AETHER_ALONE) "Aether Core" else "OpenVPN"
        val rawConfig = intent.getStringExtra(EXTRA_RAW_CONFIG)
          ?: if (connectionMode == ConnectionMode.AETHER_ALONE) "" else return START_NOT_STICKY
        val username = intent.getStringExtra(EXTRA_USERNAME) ?: ""
        val password = intent.getStringExtra(EXTRA_PASSWORD) ?: ""
        listenAddress = intent.getStringExtra(EXTRA_LISTEN_ADDRESS) ?: "127.0.0.1"
        listenPort = intent.getIntExtra(EXTRA_LISTEN_PORT, 10810)
        socksUsername = intent.getStringExtra(EXTRA_SOCKS_USERNAME) ?: ""
        socksPassword = intent.getStringExtra(EXTRA_SOCKS_PASSWORD) ?: ""
        vpnMode = intent.getBooleanExtra(EXTRA_VPN_MODE, false)

        startEngine(profileId, profileName, rawConfig, username, password)
        return START_STICKY
      }
      else -> return START_NOT_STICKY
    }
  }

  override fun onDestroy() {
    stopEngine(errorMessage = null)
    super.onDestroy()
  }

  private fun startEngine(
    profileId: String,
    profileName: String,
    rawConfig: String,
    username: String,
    password: String,
  ) {
    stopResourcesOnly()
    activeProfileId = profileId
    activeProfileName = profileName
    val endpoint = "$listenAddress:$listenPort"

    startForegroundCompat("Connecting to $profileName...")
    EngineStateHolder.update {
      it.copy(
        state = EngineState.CONNECTING,
        activeProfileId = profileId,
        activeProfileName = profileName,
        socksEndpoint = endpoint,
        tunnelIp = null,
        activeConnections = 0,
        bytesIn = 0L,
        bytesOut = 0L,
        errorMessage = null,
        aetherEnabled = aetherEnabled,
        connectionMode = connectionMode,
        vpnModeEnabled = vpnMode,
        stageLabel = if (connectionMode == ConnectionMode.AETHER_ALONE) {
          "Starting Aether Core..."
        } else {
          "Connecting to OpenVPN..."
        },
      )
    }

    val aetherSettings: AetherSettings = ConfigRepository(this).aetherSettings.value

    if (connectionMode == ConnectionMode.AETHER_ALONE) {
      LogStore.i(
        TAG,
        "Starting engine in Aether Alone mode (proto=${aetherSettings.protocol}, psiphon=${aetherSettings.psiphonMode}), " +
          "SOCKS5=$endpoint, vpnMode=$vpnMode",
      )
      val useAuthFrontend = socksUsername.isNotEmpty() || socksPassword.isNotEmpty()
      val aetherBindHost = if (useAuthFrontend) "127.0.0.1" else listenAddress
      val aetherBindPort = if (useAuthFrontend) allocateLoopbackPort() else listenPort

      val manager = AetherProcessManager(this)
      aetherManager = manager
      manager.start(
        settings = aetherSettings,
        upstreamSocksPort = null,
        bindAddress = aetherBindHost,
        bindPort = aetherBindPort,
        onStageUpdate = { aetherStage ->
          EngineStateHolder.update { cur ->
            if (cur.state == EngineState.CONNECTING) {
              cur.copy(stageLabel = aetherStage)
            } else {
              cur
            }
          }
        },
        onReady = {
          if (useAuthFrontend) {
            val frontend = Socks5ProxyServer(
              listenAddress = listenAddress,
              listenPort = listenPort,
              dialer = Socks5UpstreamDialer("127.0.0.1", aetherBindPort),
              authUsername = socksUsername,
              authPassword = socksPassword,
            )
            frontend.start()
            authFrontendServer = frontend
            onFinalProxyReady(tunnelIp = null, finalPort = frontend.boundPort)
          } else {
            onFinalProxyReady(tunnelIp = null, finalPort = listenPort)
          }
        },
        onExited = { errMsg ->
          if (errMsg != null) {
            stopEngine(errorMessage = errMsg)
          }
        },
      )
      return
    }

    val parsed = OvpnParser.parse(rawConfig).getOrElse { err ->
      val msg = err.message ?: "Failed to parse OpenVPN config"
      LogStore.e(TAG, msg)
      stopEngine(errorMessage = msg)
      return
    }

    LogStore.i(
      TAG,
      "Starting engine for '$profileName' (${parsed.protocol.uppercase()} ${parsed.remoteHost}:${parsed.remotePort}), " +
        "SOCKS5=$endpoint, aether=$aetherEnabled, vpnMode=$vpnMode",
    )

    val engine = IcsOpenVpnEngine(
      context = this,
      rawConfig = rawConfig,
      username = username,
      password = password,
      onStageUpdate = { stage ->
        EngineStateHolder.update { cur ->
          if (cur.state == EngineState.CONNECTING) {
            cur.copy(stageLabel = stage)
          } else {
            cur
          }
        }
      },
      onTunnelFdReady = { tunnelConfig, tunFd ->
        runCatching { authFrontendServer?.stop() }
        authFrontendServer = null
        runCatching { aetherManager?.stop() }
        aetherManager = null
        runCatching { netstackManager?.stop() }
        netstackManager = null

        val nsManager = NetstackProcessManager(this)
        netstackManager = nsManager

        if (!aetherEnabled) {
          nsManager.start(
            tunnelConfig = tunnelConfig,
            tunFd = tunFd,
            listenAddress = listenAddress,
            listenPort = listenPort,
            username = socksUsername,
            password = socksPassword,
            onReady = { boundPort ->
              onFinalProxyReady(tunnelConfig.localIp, boundPort)
            },
            onExited = { errMsg ->
              if (errMsg != null) {
                stopEngine(errorMessage = errMsg)
              }
            },
          )
        } else {
          nsManager.start(
            tunnelConfig = tunnelConfig,
            tunFd = tunFd,
            listenAddress = "127.0.0.1",
            listenPort = 0,
            onReady = { upstreamPort ->
              LogStore.i(TAG, "OpenVPN internal gVisor SOCKS5 ready on 127.0.0.1:$upstreamPort; launching Aether core...")

              EngineStateHolder.update {
                it.copy(
                  state = EngineState.CONNECTING,
                  tunnelIp = tunnelConfig.localIp,
                  stageLabel = "OpenVPN connected • Connecting to Aether...",
                )
              }
              updateNotification("OpenVPN up • Connecting to Aether...")

              val useAuthFrontend = socksUsername.isNotEmpty() || socksPassword.isNotEmpty()
              val aetherBindHost = if (useAuthFrontend) "127.0.0.1" else listenAddress
              val aetherBindPort = if (useAuthFrontend) allocateLoopbackPort() else listenPort

              val manager = AetherProcessManager(this)
              aetherManager = manager
              manager.start(
                settings = aetherSettings,
                upstreamSocksPort = upstreamPort,
                bindAddress = aetherBindHost,
                bindPort = aetherBindPort,
                onStageUpdate = { aetherStage ->
                  EngineStateHolder.update { cur ->
                    if (cur.state == EngineState.CONNECTING) {
                      cur.copy(stageLabel = aetherStage)
                    } else {
                      cur
                    }
                  }
                },
                onReady = {
                  if (useAuthFrontend) {
                    val frontend = Socks5ProxyServer(
                      listenAddress = listenAddress,
                      listenPort = listenPort,
                      dialer = Socks5UpstreamDialer("127.0.0.1", aetherBindPort),
                      authUsername = socksUsername,
                      authPassword = socksPassword,
                    )
                    frontend.start()
                    authFrontendServer = frontend
                    onFinalProxyReady(tunnelConfig.localIp, frontend.boundPort)
                  } else {
                    onFinalProxyReady(tunnelConfig.localIp, listenPort)
                  }
                },
                onExited = { errMsg ->
                  if (errMsg != null) {
                    stopEngine(errorMessage = errMsg)
                  }
                },
              )
            },
            onExited = { errMsg ->
              if (errMsg != null) {
                stopEngine(errorMessage = errMsg)
              }
            },
          )
        }
      },
      onDisconnected = { error ->
        if (error != null) {
          stopEngine(errorMessage = error)
        } else if (EngineStateHolder.status.value.state != EngineState.DISCONNECTED) {
          stopEngine(errorMessage = null)
        }
      },
    )

    openVpnEngine = engine
    engine.start()
  }

  private fun onFinalProxyReady(tunnelIp: String?, finalPort: Int) {
    if (vpnMode) {
      val dialHost = if (listenAddress == "0.0.0.0" || listenAddress == "::") "127.0.0.1" else listenAddress
      val splitSettings = ConfigRepository(this).splitTunnelSettings.value
      startService(
        TunnelVpnService.createStartIntent(
          context = this,
          socksHost = dialHost,
          socksPort = finalPort,
          socksUsername = socksUsername,
          socksPassword = socksPassword,
          splitMode = splitSettings.mode,
          splitPackages = splitSettings.selectedPackages,
        )
      )
      vpnServiceStarted = true
    }
    EngineStateHolder.update {
      it.copy(
        state = EngineState.CONNECTED,
        tunnelIp = tunnelIp,
        socksEndpoint = "$listenAddress:$finalPort",
        errorMessage = null,
        connectionMode = connectionMode,
        stageLabel = when (connectionMode) {
          ConnectionMode.AETHER_ALONE -> "Aether Core → SOCKS5"
          ConnectionMode.AETHER_OVER_OPENVPN -> "OpenVPN → Aether WARP"
          ConnectionMode.OPENVPN_ONLY -> "OpenVPN → SOCKS5"
        },
      )
    }
    val modeStr = if (vpnMode) "VPN Mode" else "Proxy Mode"
    updateNotification("Connected ($modeStr) • SOCKS5 $listenAddress:$finalPort")
    LogStore.i(
      TAG,
      "Engine CONNECTED ($modeStr, mode=${connectionMode.id}). Tunnel=${tunnelIp ?: "direct"}, SOCKS5=$listenAddress:$finalPort",
    )
  }

  private fun stopEngine(errorMessage: String?) {
    stopResourcesOnly()
    val endpoint = "$listenAddress:$listenPort"
    EngineStateHolder.update {
      it.copy(
        state = if (errorMessage != null) EngineState.ERROR else EngineState.DISCONNECTED,
        socksEndpoint = endpoint,
        tunnelIp = null,
        activeConnections = 0,
        errorMessage = errorMessage,
        stageLabel = null,
      )
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } else {
      @Suppress("DEPRECATION")
      stopForeground(true)
    }
    stopSelf()
  }

  private fun stopResourcesOnly() {
    if (vpnServiceStarted) {
      runCatching { startService(TunnelVpnService.createStopIntent(this)) }
      vpnServiceStarted = false
    }
    runCatching { authFrontendServer?.stop() }
    authFrontendServer = null
    runCatching { aetherManager?.stop() }
    aetherManager = null
    runCatching { netstackManager?.stop() }
    netstackManager = null
    runCatching { openVpnEngine?.stop() }
    openVpnEngine = null
  }

  private fun allocateLoopbackPort(): Int =
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

  private fun startForegroundCompat(text: String) {
    val notification = buildNotification(text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun updateNotification(text: String) {
    val nm = getSystemService(NotificationManager::class.java) ?: return
    nm.notify(NOTIFICATION_ID, buildNotification(text))
  }

  private fun buildNotification(text: String): Notification {
    val launchIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
    }
    val pendingOpen = PendingIntent.getActivity(
      this,
      0,
      launchIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val stopIntent = Intent(this, OpenVpnSocksService::class.java).apply {
      action = ACTION_STOP
    }
    val pendingStop = PendingIntent.getService(
      this,
      1,
      stopIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(this, CHANNEL_ID)
    } else {
      @Suppress("DEPRECATION")
      Notification.Builder(this)
    }

    return builder
      .setContentTitle(getString(R.string.app_name))
      .setContentText(text)
      .setSmallIcon(R.drawable.ic_vpn)
      .setContentIntent(pendingOpen)
      .addAction(
        Notification.Action.Builder(null, "Stop", pendingStop).build()
      )
      .setOngoing(true)
      .build()
  }

  private fun ensureNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(NotificationManager::class.java) ?: return
      val channel = NotificationChannel(
        CHANNEL_ID,
        "SocksGate Service",
        NotificationManager.IMPORTANCE_LOW,
      )
      nm.createNotificationChannel(channel)
    }
  }

  companion object {
    private const val TAG = "VpnService"
    private const val CHANNEL_ID = "ovpn_socks_channel"
    private const val NOTIFICATION_ID = 101

    const val ACTION_START = "com.socksgate.ACTION_START"
    const val ACTION_STOP = "com.socksgate.ACTION_STOP"

    private const val EXTRA_PROFILE_ID = "extra_profile_id"
    private const val EXTRA_PROFILE_NAME = "extra_profile_name"
    private const val EXTRA_RAW_CONFIG = "extra_raw_config"
    private const val EXTRA_USERNAME = "extra_username"
    private const val EXTRA_PASSWORD = "extra_password"
    private const val EXTRA_LISTEN_ADDRESS = "extra_listen_address"
    private const val EXTRA_LISTEN_PORT = "extra_listen_port"
    private const val EXTRA_SOCKS_USERNAME = "extra_socks_username"
    private const val EXTRA_SOCKS_PASSWORD = "extra_socks_password"
    private const val EXTRA_VPN_MODE = "extra_vpn_mode"
    private const val EXTRA_AETHER_ENABLED = "extra_aether_enabled"
    private const val EXTRA_CONNECTION_MODE = "extra_connection_mode"

    fun createStartIntent(
      context: Context,
      profileId: String,
      profileName: String,
      rawConfig: String,
      username: String,
      password: String,
      listenAddress: String,
      listenPort: Int,
      socksUsername: String = "",
      socksPassword: String = "",
      vpnMode: Boolean = false,
      aetherEnabled: Boolean = false,
      connectionMode: ConnectionMode = if (aetherEnabled) {
        ConnectionMode.AETHER_OVER_OPENVPN
      } else {
        ConnectionMode.OPENVPN_ONLY
      },
    ): Intent = Intent(context, OpenVpnSocksService::class.java).apply {
      action = ACTION_START
      putExtra(EXTRA_PROFILE_ID, profileId)
      putExtra(EXTRA_PROFILE_NAME, profileName)
      putExtra(EXTRA_RAW_CONFIG, rawConfig)
      putExtra(EXTRA_USERNAME, username)
      putExtra(EXTRA_PASSWORD, password)
      putExtra(EXTRA_LISTEN_ADDRESS, listenAddress)
      putExtra(EXTRA_LISTEN_PORT, listenPort)
      putExtra(EXTRA_SOCKS_USERNAME, socksUsername)
      putExtra(EXTRA_SOCKS_PASSWORD, socksPassword)
      putExtra(EXTRA_VPN_MODE, vpnMode)
      putExtra(EXTRA_AETHER_ENABLED, connectionMode != ConnectionMode.OPENVPN_ONLY)
      putExtra(EXTRA_CONNECTION_MODE, connectionMode.id)
    }

    fun createStopIntent(context: Context): Intent =
      Intent(context, OpenVpnSocksService::class.java).apply {
        action = ACTION_STOP
      }
  }
}
