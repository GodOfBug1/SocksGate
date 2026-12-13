package com.socksgate.data

data class OvpnProfile(
  val id: String,
  val name: String,
  val remoteHost: String,
  val remotePort: Int,
  val protocol: String,
  val cipher: String,
  val requiresAuth: Boolean,
  val hasTlsAuth: Boolean,
  val hasTlsCrypt: Boolean,
  val configFileName: String,
  val savedUsername: String = "",
  val savedPassword: String = "",
  val saveCredentials: Boolean = false,
  val importedAt: Long = System.currentTimeMillis(),
)

data class ProxySettings(
  val listenAddress: String = "127.0.0.1",
  val listenPort: Int = 10810,
  val checkUrl: String = "https://cp.cloudflare.com",
  val vpnMode: Boolean = false,
  val username: String = "",
  val password: String = "",
)

enum class ConnectionMode(val id: String, val label: String) {
  OPENVPN_ONLY("openvpn_only", "OpenVPN only"),
  AETHER_OVER_OPENVPN("aether_over_openvpn", "Use Aether over OpenVPN"),
  AETHER_ALONE("aether_alone", "Use Aether alone");

  companion object {
    fun fromId(id: String?, legacyAetherEnabled: Boolean = false): ConnectionMode =
      entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
        ?: if (legacyAetherEnabled) AETHER_OVER_OPENVPN else OPENVPN_ONLY
  }
}

data class AetherSettings(
  val enabled: Boolean = false,
  val connectionMode: ConnectionMode = ConnectionMode.OPENVPN_ONLY,
  val protocol: String = "masque",
  val useHttp2: Boolean = true,
  val scanMode: String = "turbo",
  val noizeProfile: String = "balanced",
  val peerEndpoint: String = "",
  val masqueSni: String = "www.cloudflare.com",
  val fragment: Boolean = false,
  val echMode: String = "",
  val dnsServers: String = "",
  val apiAddress: String = "",
  val apiHost: String = "",
  val quickReconnect: Boolean = true,
  val warpPublicKey: String = "",
  val warpPrivateKey: String = "",
  val deviceId: String = "",
  val psiphonMode: String = "off",
  val psiphonShape: String = "auto",
  val psiphonRegion: String = "",
  val psiphonHttpBind: String = "",
  val psiphonConfigJson: String = "",
  val psiphonCdnIps: String = "",
  val psiphonCdnSni: String = "",
  val psiphonCdnSets: String = "",
  val nat64: String = "auto",
  val goolPeer: String = "",
  val exitLoc: String = "",
  val handshakeVia: String = "",
  val opener: String = "auto",
  val insecure: Boolean = false,
)

enum class EngineState {
  DISCONNECTED,
  CONNECTING,
  CONNECTED,
  DISCONNECTING,
  ERROR,
}

data class EngineStatus(
  val state: EngineState = EngineState.DISCONNECTED,
  val activeProfileId: String? = null,
  val activeProfileName: String? = null,
  val socksEndpoint: String = "127.0.0.1:10810",
  val tunnelIp: String? = null,
  val activeConnections: Int = 0,
  val bytesIn: Long = 0L,
  val bytesOut: Long = 0L,
  val errorMessage: String? = null,
  val aetherEnabled: Boolean = false,
  val connectionMode: ConnectionMode = ConnectionMode.OPENVPN_ONLY,
  val vpnModeEnabled: Boolean = false,
  val stageLabel: String? = null,
)

enum class LogLevel {
  DEBUG,
  INFO,
  WARN,
  ERROR,
}

data class LogEntry(
  val id: Long,
  val timestamp: Long,
  val level: LogLevel,
  val tag: String,
  val message: String,
)
