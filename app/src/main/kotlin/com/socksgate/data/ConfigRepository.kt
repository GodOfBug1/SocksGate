package com.socksgate.data

import android.content.Context
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class ConfigRepository(context: Context) {
  private val appContext = context.applicationContext
  private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val ovpnDir = File(appContext.filesDir, "ovpn").apply { mkdirs() }

  private val sessionCredentials = ConcurrentHashMap<String, Pair<String, String>>()

  private val _profiles = MutableStateFlow(loadProfiles())
  val profiles: StateFlow<List<OvpnProfile>> = _profiles.asStateFlow()

  private val _selectedProfileId = MutableStateFlow(
    prefs.getString(KEY_SELECTED_PROFILE_ID, null)
      ?: _profiles.value.firstOrNull()?.id
  )
  val selectedProfileId: StateFlow<String?> = _selectedProfileId.asStateFlow()

  private val _proxySettings = MutableStateFlow(loadProxySettings())
  val proxySettings: StateFlow<ProxySettings> = _proxySettings.asStateFlow()

  private val _aetherSettings = MutableStateFlow(loadAetherSettings())
  val aetherSettings: StateFlow<AetherSettings> = _aetherSettings.asStateFlow()

  private val _splitTunnelSettings = MutableStateFlow(loadSplitTunnelSettings())
  val splitTunnelSettings: StateFlow<SplitTunnelSettings> = _splitTunnelSettings.asStateFlow()

  fun importConfig(displayName: String, rawContent: String): Result<OvpnProfile> {
    val parsed = OvpnParser.parse(rawContent).getOrElse { return Result.failure(it) }
    val id = UUID.randomUUID().toString()
    val fileName = "$id.ovpn"
    File(ovpnDir, fileName).writeText(rawContent)

    val cleanName = displayName.trim().ifEmpty { "${parsed.remoteHost}.ovpn" }
    val profile = OvpnProfile(
      id = id,
      name = cleanName,
      remoteHost = parsed.remoteHost,
      remotePort = parsed.remotePort,
      protocol = parsed.protocol,
      cipher = parsed.cipher,
      requiresAuth = parsed.requiresAuth,
      hasTlsAuth = parsed.tlsAuthKey != null,
      hasTlsCrypt = parsed.tlsCryptKey != null,
      configFileName = fileName,
    )

    val updated = listOf(profile) + _profiles.value
    _profiles.value = updated
    saveProfiles(updated)
    selectProfile(profile.id)
    return Result.success(profile)
  }

  fun updateCredentials(
    profileId: String,
    username: String,
    password: String,
    saveForNext: Boolean,
  ) {
    if (username.isNotBlank() || password.isNotBlank()) {
      sessionCredentials[profileId] = username to password
    } else {
      sessionCredentials.remove(profileId)
    }

    val updated = _profiles.value.map { profile ->
      if (profile.id == profileId) {
        if (saveForNext) {
          profile.copy(
            savedUsername = username,
            savedPassword = password,
            saveCredentials = true,
          )
        } else {
          profile.copy(
            savedUsername = "",
            savedPassword = "",
            saveCredentials = false,
          )
        }
      } else {
        profile
      }
    }
    _profiles.value = updated
    saveProfiles(updated)
  }

  fun getCredentialsForConnection(profileId: String): Pair<String, String>? {
    sessionCredentials[profileId]?.let { return it }
    val profile = _profiles.value.firstOrNull { it.id == profileId } ?: return null
    if (profile.saveCredentials && (profile.savedUsername.isNotEmpty() || profile.savedPassword.isNotEmpty())) {
      return profile.savedUsername to profile.savedPassword
    }
    return null
  }

  fun readRawConfig(profile: OvpnProfile): String? {
    val file = File(ovpnDir, profile.configFileName)
    return if (file.exists()) file.readText() else null
  }

  fun selectProfile(profileId: String?) {
    _selectedProfileId.value = profileId
    prefs.edit().putString(KEY_SELECTED_PROFILE_ID, profileId).apply()
  }

  fun moveProfile(fromIndex: Int, toIndex: Int) {
    val current = _profiles.value
    val updated = current.moved(fromIndex, toIndex)
    if (updated !== current) {
      _profiles.value = updated
      saveProfiles(updated)
    }
  }

  fun deleteProfile(profileId: String) {
    val target = _profiles.value.firstOrNull { it.id == profileId }
    if (target != null) {
      File(ovpnDir, target.configFileName).delete()
    }
    sessionCredentials.remove(profileId)
    val updated = _profiles.value.filterNot { it.id == profileId }
    _profiles.value = updated
    saveProfiles(updated)
    if (_selectedProfileId.value == profileId) {
      selectProfile(updated.firstOrNull()?.id)
    }
  }

  fun updateProfileConfig(
    profileId: String,
    newName: String,
    newHost: String,
    newPort: Int,
    newProtocol: String,
    newCipher: String,
    rawOverride: String? = null,
  ): Result<OvpnProfile> {
    val existing = _profiles.value.firstOrNull { it.id == profileId }
      ?: return Result.failure(IllegalArgumentException("Profile not found"))
    val file = File(ovpnDir, existing.configFileName)
    val currentRaw = if (file.exists()) file.readText() else ""

    val finalRaw = rawOverride?.takeIf { it.isNotBlank() } ?: rewriteOvpnDirectives(
      rawContent = currentRaw,
      host = newHost.trim(),
      port = newPort,
      protocol = newProtocol.lowercase(),
      cipher = newCipher.trim().uppercase(),
    )

    val parsed = OvpnParser.parse(finalRaw).getOrElse { return Result.failure(it) }
    file.writeText(finalRaw)

    val updatedProfile = existing.copy(
      name = newName.trim().ifEmpty { existing.name },
      remoteHost = parsed.remoteHost,
      remotePort = parsed.remotePort,
      protocol = parsed.protocol,
      cipher = parsed.cipher,
      requiresAuth = parsed.requiresAuth,
      hasTlsAuth = parsed.tlsAuthKey != null,
      hasTlsCrypt = parsed.tlsCryptKey != null,
    )
    val updatedList = _profiles.value.map { if (it.id == profileId) updatedProfile else it }
    _profiles.value = updatedList
    saveProfiles(updatedList)
    return Result.success(updatedProfile)
  }

  private fun rewriteOvpnDirectives(
    rawContent: String,
    host: String,
    port: Int,
    protocol: String,
    cipher: String,
  ): String {
    val lines = rawContent.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    val out = mutableListOf<String>()
    var replacedRemote = false
    var replacedProto = false
    var replacedCipher = false
    var insideXml = false

    for (line in lines) {
      val trimmed = line.trim()
      if (trimmed.startsWith("<") && trimmed.endsWith(">") && !trimmed.startsWith("</")) {
        insideXml = true
        out.add(line)
        continue
      }
      if (trimmed.startsWith("</") && trimmed.endsWith(">")) {
        insideXml = false
        out.add(line)
        continue
      }
      if (insideXml || trimmed.startsWith("#") || trimmed.startsWith(";")) {
        out.add(line)
        continue
      }
      val first = trimmed.split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
      when {
        first == "remote" && !replacedRemote -> {
          out.add("remote $host $port")
          replacedRemote = true
        }
        first == "proto" && !replacedProto -> {
          out.add("proto $protocol")
          replacedProto = true
        }
        (first == "data-ciphers" || first == "cipher") && cipher.isNotBlank() && !replacedCipher -> {
          out.add(if (first == "data-ciphers") "data-ciphers $cipher" else "cipher $cipher")
          replacedCipher = true
        }
        else -> out.add(line)
      }
    }
    if (!replacedRemote) out.add(0, "remote $host $port")
    if (!replacedProto) out.add(1, "proto $protocol")
    return out.joinToString("\n")
  }

  fun updateProxySettings(
    address: String,
    port: Int,
    checkUrl: String = _proxySettings.value.checkUrl,
    username: String = _proxySettings.value.username,
    password: String = _proxySettings.value.password,
  ) {
    val cleanUsername = username.trim()
    val settings = _proxySettings.value.copy(
      listenAddress = address.trim(),
      listenPort = port,
      checkUrl = checkUrl.trim().ifEmpty { DEFAULT_CHECK_URL },
      username = cleanUsername,
      password = password,
    )
    _proxySettings.value = settings
    prefs.edit()
      .putString(KEY_LISTEN_ADDRESS, settings.listenAddress)
      .putInt(KEY_LISTEN_PORT, settings.listenPort)
      .putString(KEY_CHECK_URL, settings.checkUrl)
      .putString(KEY_SOCKS_USERNAME, settings.username)
      .putString(KEY_SOCKS_PASSWORD, settings.password)
      .apply()
  }

  fun setVpnMode(enabled: Boolean) {
    val settings = _proxySettings.value.copy(vpnMode = enabled)
    _proxySettings.value = settings
    prefs.edit().putBoolean(KEY_VPN_MODE, enabled).apply()
  }

  fun updateAetherSettings(settings: AetherSettings) {
    _aetherSettings.value = settings
    saveAetherSettings(settings)
  }

  fun setConnectionMode(mode: ConnectionMode) {
    val updated = _aetherSettings.value.copy(
      connectionMode = mode,
      enabled = mode != ConnectionMode.OPENVPN_ONLY,
    )
    _aetherSettings.value = updated
    saveAetherSettings(updated)
  }

  fun setAetherEnabled(enabled: Boolean) {
    setConnectionMode(if (enabled) ConnectionMode.AETHER_OVER_OPENVPN else ConnectionMode.OPENVPN_ONLY)
  }

  fun setSplitTunnelMode(mode: SplitTunnelMode) {
    val updated = _splitTunnelSettings.value.copy(mode = mode)
    _splitTunnelSettings.value = updated
    saveSplitTunnelSettings(updated)
  }

  fun toggleSplitTunnelPackage(packageName: String) {
    val clean = packageName.trim()
    if (clean.isEmpty()) return
    val current = _splitTunnelSettings.value
    val nextSet = if (current.selectedPackages.contains(clean)) {
      current.selectedPackages - clean
    } else {
      current.selectedPackages + clean
    }
    val updated = current.copy(selectedPackages = nextSet)
    _splitTunnelSettings.value = updated
    saveSplitTunnelSettings(updated)
  }

  fun clearSplitTunnelPackages() {
    val updated = _splitTunnelSettings.value.copy(selectedPackages = emptySet())
    _splitTunnelSettings.value = updated
    saveSplitTunnelSettings(updated)
  }

  private fun loadProfiles(): List<OvpnProfile> {
    val raw = prefs.getString(KEY_PROFILES_JSON, null) ?: return emptyList()
    return runCatching {
      val arr = JSONArray(raw)
      buildList {
        for (i in 0 until arr.length()) {
          val obj = arr.getJSONObject(i)
          add(
            OvpnProfile(
              id = obj.getString("id"),
              name = obj.getString("name"),
              remoteHost = obj.getString("remoteHost"),
              remotePort = obj.getInt("remotePort"),
              protocol = obj.getString("protocol"),
              cipher = obj.optString("cipher", "AES-256-GCM"),
              requiresAuth = obj.optBoolean("requiresAuth", false),
              hasTlsAuth = obj.optBoolean("hasTlsAuth", false),
              hasTlsCrypt = obj.optBoolean("hasTlsCrypt", false),
              configFileName = obj.getString("configFileName"),
              savedUsername = obj.optString("savedUsername", ""),
              savedPassword = obj.optString("savedPassword", ""),
              saveCredentials = obj.optBoolean("saveCredentials", false),
              importedAt = obj.optLong("importedAt", 0L),
            )
          )
        }
      }
    }.getOrDefault(emptyList())
  }

  private fun saveProfiles(list: List<OvpnProfile>) {
    val arr = JSONArray()
    for (p in list) {
      val obj = JSONObject()
        .put("id", p.id)
        .put("name", p.name)
        .put("remoteHost", p.remoteHost)
        .put("remotePort", p.remotePort)
        .put("protocol", p.protocol)
        .put("cipher", p.cipher)
        .put("requiresAuth", p.requiresAuth)
        .put("hasTlsAuth", p.hasTlsAuth)
        .put("hasTlsCrypt", p.hasTlsCrypt)
        .put("configFileName", p.configFileName)
        .put("savedUsername", p.savedUsername)
        .put("savedPassword", p.savedPassword)
        .put("saveCredentials", p.saveCredentials)
        .put("importedAt", p.importedAt)
      arr.put(obj)
    }
    prefs.edit().putString(KEY_PROFILES_JSON, arr.toString()).apply()
  }

  private fun loadProxySettings(): ProxySettings {
    val addr = prefs.getString(KEY_LISTEN_ADDRESS, "127.0.0.1") ?: "127.0.0.1"
    val port = prefs.getInt(KEY_LISTEN_PORT, 10810)
    val checkUrl = prefs.getString(KEY_CHECK_URL, DEFAULT_CHECK_URL) ?: DEFAULT_CHECK_URL
    val vpnMode = prefs.getBoolean(KEY_VPN_MODE, false)
    val username = prefs.getString(KEY_SOCKS_USERNAME, "") ?: ""
    val password = prefs.getString(KEY_SOCKS_PASSWORD, "") ?: ""
    return ProxySettings(
      listenAddress = addr,
      listenPort = port,
      checkUrl = checkUrl,
      vpnMode = vpnMode,
      username = username,
      password = password,
    )
  }

  private fun loadAetherSettings(): AetherSettings {
    val raw = prefs.getString(KEY_AETHER_JSON, null) ?: return AetherSettings()
    return runCatching {
      val obj = JSONObject(raw)
      val legacyEnabled = obj.optBoolean("enabled", false)
      val mode = ConnectionMode.fromId(
        obj.optString("connectionMode", "").ifBlank { null },
        legacyEnabled,
      )
      AetherSettings(
        enabled = mode != ConnectionMode.OPENVPN_ONLY,
        connectionMode = mode,
        protocol = obj.optString("protocol", "masque"),
        useHttp2 = obj.optBoolean("useHttp2", true),
        scanMode = obj.optString("scanMode", "turbo"),
        noizeProfile = obj.optString("noizeProfile", "balanced"),
        peerEndpoint = obj.optString("peerEndpoint", ""),
        masqueSni = obj.optString("masqueSni", "www.cloudflare.com"),
        fragment = obj.optBoolean("fragment", false),
        echMode = obj.optString("echMode", ""),
        dnsServers = obj.optString("dnsServers", ""),
        apiAddress = obj.optString("apiAddress", ""),
        apiHost = obj.optString("apiHost", ""),
        quickReconnect = obj.optBoolean("quickReconnect", true),
        warpPublicKey = obj.optString("warpPublicKey", ""),
        warpPrivateKey = obj.optString("warpPrivateKey", ""),
        deviceId = obj.optString("deviceId", ""),
        psiphonMode = obj.optString("psiphonMode", "off"),
        psiphonShape = obj.optString("psiphonShape", "auto"),
        psiphonRegion = obj.optString("psiphonRegion", ""),
        psiphonHttpBind = obj.optString("psiphonHttpBind", ""),
        psiphonConfigJson = obj.optString("psiphonConfigJson", ""),
        psiphonCdnIps = obj.optString("psiphonCdnIps", ""),
        psiphonCdnSni = obj.optString("psiphonCdnSni", ""),
        psiphonCdnSets = obj.optString("psiphonCdnSets", ""),
        nat64 = obj.optString("nat64", "auto"),
        goolPeer = obj.optString("goolPeer", ""),
        exitLoc = obj.optString("exitLoc", ""),
        handshakeVia = obj.optString("handshakeVia", ""),
        opener = obj.optString("opener", "auto"),
        insecure = obj.optBoolean("insecure", false),
      )
    }.getOrDefault(AetherSettings())
  }

  private fun saveAetherSettings(s: AetherSettings) {
    val obj = JSONObject()
      .put("enabled", s.connectionMode != ConnectionMode.OPENVPN_ONLY)
      .put("connectionMode", s.connectionMode.id)
      .put("protocol", s.protocol)
      .put("useHttp2", s.useHttp2)
      .put("scanMode", s.scanMode)
      .put("noizeProfile", s.noizeProfile)
      .put("peerEndpoint", s.peerEndpoint)
      .put("masqueSni", s.masqueSni)
      .put("fragment", s.fragment)
      .put("echMode", s.echMode)
      .put("dnsServers", s.dnsServers)
      .put("apiAddress", s.apiAddress)
      .put("apiHost", s.apiHost)
      .put("quickReconnect", s.quickReconnect)
      .put("warpPublicKey", s.warpPublicKey)
      .put("warpPrivateKey", s.warpPrivateKey)
      .put("deviceId", s.deviceId)
      .put("psiphonMode", s.psiphonMode)
      .put("psiphonShape", s.psiphonShape)
      .put("psiphonRegion", s.psiphonRegion)
      .put("psiphonHttpBind", s.psiphonHttpBind)
      .put("psiphonConfigJson", s.psiphonConfigJson)
      .put("psiphonCdnIps", s.psiphonCdnIps)
      .put("psiphonCdnSni", s.psiphonCdnSni)
      .put("psiphonCdnSets", s.psiphonCdnSets)
      .put("nat64", s.nat64)
      .put("goolPeer", s.goolPeer)
      .put("exitLoc", s.exitLoc)
      .put("handshakeVia", s.handshakeVia)
      .put("opener", s.opener)
      .put("insecure", s.insecure)
    prefs.edit().putString(KEY_AETHER_JSON, obj.toString()).apply()
  }

  private fun loadSplitTunnelSettings(): SplitTunnelSettings {
    val raw = prefs.getString(KEY_SPLIT_TUNNEL_JSON, null) ?: return SplitTunnelSettings()
    return runCatching {
      val obj = JSONObject(raw)
      val mode = SplitTunnelMode.fromId(obj.optString("mode", "off"))
      val pkgsArray = obj.optJSONArray("packages")
      val pkgs = buildSet {
        if (pkgsArray != null) {
          for (i in 0 until pkgsArray.length()) {
            val p = pkgsArray.optString(i, "").trim()
            if (p.isNotEmpty()) add(p)
          }
        }
      }
      SplitTunnelSettings(mode = mode, selectedPackages = pkgs)
    }.getOrDefault(SplitTunnelSettings())
  }

  private fun saveSplitTunnelSettings(s: SplitTunnelSettings) {
    val arr = JSONArray()
    s.selectedPackages.sorted().forEach { arr.put(it) }
    val obj = JSONObject()
      .put("mode", s.mode.id)
      .put("packages", arr)
    prefs.edit().putString(KEY_SPLIT_TUNNEL_JSON, obj.toString()).apply()
  }

  companion object {
    private const val PREFS_NAME = "ovpn_socks_prefs"
    private const val KEY_PROFILES_JSON = "profiles_json"
    private const val KEY_SELECTED_PROFILE_ID = "selected_profile_id"
    private const val KEY_LISTEN_ADDRESS = "listen_address"
    private const val KEY_LISTEN_PORT = "listen_port"
    private const val KEY_CHECK_URL = "check_url"
    private const val KEY_VPN_MODE = "vpn_mode"
    private const val KEY_SOCKS_USERNAME = "socks_username"
    private const val KEY_SOCKS_PASSWORD = "socks_password"
    private const val KEY_AETHER_JSON = "aether_settings_json"
    private const val KEY_SPLIT_TUNNEL_JSON = "split_tunnel_settings_json"
    private const val DEFAULT_CHECK_URL = "https://cp.cloudflare.com"
  }
}
