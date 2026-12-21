package com.socksgate.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.socksgate.data.AetherSettings
import com.socksgate.data.ConfigRepository
import com.socksgate.data.ConnectionMode
import com.socksgate.data.EngineStatus
import com.socksgate.data.LogEntry
import com.socksgate.data.LogStore
import com.socksgate.data.OvpnProfile
import com.socksgate.data.ProxySettings
import com.socksgate.data.SplitTunnelMode
import com.socksgate.data.SplitTunnelSettings
import com.socksgate.data.WarpKeyGenerator
import com.socksgate.vpn.AetherProcessManager
import com.socksgate.vpn.ConnectionCheckResult
import com.socksgate.vpn.ConnectivityChecker
import com.socksgate.vpn.EngineStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.URI

data class CredentialPromptState(
  val profileId: String,
  val profileName: String,
  val initialUsername: String,
  val initialPassword: String,
  val initialSave: Boolean,
  val startAfterSave: Boolean,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
  private val repository = ConfigRepository(application)

  val profiles: StateFlow<List<OvpnProfile>> = repository.profiles
  val selectedProfileId: StateFlow<String?> = repository.selectedProfileId
  val proxySettings: StateFlow<ProxySettings> = repository.proxySettings
  val aetherSettings: StateFlow<AetherSettings> = repository.aetherSettings
  val splitTunnelSettings: StateFlow<SplitTunnelSettings> = repository.splitTunnelSettings
  val engineStatus: StateFlow<EngineStatus> = EngineStateHolder.status
  val logs: StateFlow<List<LogEntry>> = LogStore.logs

  private val _pendingCredentialPrompt = MutableStateFlow<CredentialPromptState?>(null)
  val pendingCredentialPrompt: StateFlow<CredentialPromptState?> = _pendingCredentialPrompt.asStateFlow()

  private val _uiMessage = MutableStateFlow<String?>(null)
  val uiMessage: StateFlow<String?> = _uiMessage.asStateFlow()

  private val _connectionCheckResult = MutableStateFlow<ConnectionCheckResult?>(null)
  val connectionCheckResult: StateFlow<ConnectionCheckResult?> = _connectionCheckResult.asStateFlow()

  private val _isCheckingConnection = MutableStateFlow(false)
  val isCheckingConnection: StateFlow<Boolean> = _isCheckingConnection.asStateFlow()

  private val _isRegisteringAether = MutableStateFlow(false)
  val isRegisteringAether: StateFlow<Boolean> = _isRegisteringAether.asStateFlow()

  init {
    if (LogStore.logs.value.isEmpty()) {
      val s = proxySettings.value
      LogStore.i("App", "SocksGate ready. Default proxy ${s.listenAddress}:${s.listenPort}")
    }
  }

  fun importConfigFromUri(uri: Uri) {
    val resolver = getApplication<Application>().contentResolver
    val displayName = resolveDisplayName(uri) ?: "imported.ovpn"
    val content = runCatching {
      resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
    }.getOrElse { err ->
      val msg = "Failed to read file: ${err.message}"
      LogStore.e("Import", msg)
      _uiMessage.value = msg
      return
    }

    if (content == null) {
      val msg = "Could not open selected config file"
      LogStore.e("Import", msg)
      _uiMessage.value = msg
      return
    }

    repository.importConfig(displayName, content)
      .onSuccess { profile ->
        LogStore.i(
          "Import",
          "Imported '${profile.name}' -> ${profile.protocol.uppercase()} ${profile.remoteHost}:${profile.remotePort} (${profile.cipher})",
        )
        _pendingCredentialPrompt.value = CredentialPromptState(
          profileId = profile.id,
          profileName = profile.name,
          initialUsername = profile.savedUsername,
          initialPassword = profile.savedPassword,
          initialSave = profile.saveCredentials,
          startAfterSave = false,
        )
      }
      .onFailure { err ->
        val msg = err.message ?: "Invalid OpenVPN config file"
        LogStore.e("Import", "Import failed for '$displayName': $msg")
        _uiMessage.value = msg
      }
  }

  fun openCredentialsEditor(profile: OvpnProfile, startAfterSave: Boolean = false) {
    val sessionCreds = repository.getCredentialsForConnection(profile.id)
    _pendingCredentialPrompt.value = CredentialPromptState(
      profileId = profile.id,
      profileName = profile.name,
      initialUsername = sessionCreds?.first ?: profile.savedUsername,
      initialPassword = sessionCreds?.second ?: profile.savedPassword,
      initialSave = profile.saveCredentials,
      startAfterSave = startAfterSave,
    )
  }

  fun submitCredentials(
    profileId: String,
    username: String,
    password: String,
    saveForNext: Boolean,
  ): Boolean {
    val startAfter = _pendingCredentialPrompt.value?.startAfterSave ?: false
    repository.updateCredentials(profileId, username.trim(), password, saveForNext)
    LogStore.i(
      "Auth",
      if (saveForNext) "Saved credentials for profile" else "Stored credentials for current session only",
    )
    _pendingCredentialPrompt.value = null
    return startAfter
  }

  fun dismissCredentialsPrompt() {
    _pendingCredentialPrompt.value = null
  }

  fun selectProfile(profileId: String) {
    repository.selectProfile(profileId)
  }

  fun moveProfile(fromIndex: Int, toIndex: Int) {
    repository.moveProfile(fromIndex, toIndex)
  }

  fun deleteProfile(profileId: String) {
    val name = profiles.value.firstOrNull { it.id == profileId }?.name ?: profileId
    repository.deleteProfile(profileId)
    LogStore.i("Config", "Deleted profile '$name'")
  }

  fun editProfileConfig(
    profileId: String,
    newName: String,
    newHost: String,
    portText: String,
    newProtocol: String,
    newCipher: String,
    rawOverride: String?,
  ): String? {
    if (newName.trim().isEmpty()) return "Profile name cannot be empty"
    if (rawOverride == null) {
      if (newHost.trim().isEmpty()) return "Remote host cannot be empty"
      val port = portText.trim().toIntOrNull()
      if (port == null || port !in 1..65535) return "Port must be between 1 and 65535"
      repository.updateProfileConfig(
        profileId = profileId,
        newName = newName,
        newHost = newHost,
        newPort = port,
        newProtocol = newProtocol,
        newCipher = newCipher,
        rawOverride = null,
      ).onFailure { return it.message ?: "Failed to update config" }
    } else {
      val port = portText.trim().toIntOrNull() ?: 1194
      repository.updateProfileConfig(
        profileId = profileId,
        newName = newName,
        newHost = newHost,
        newPort = port,
        newProtocol = newProtocol,
        newCipher = newCipher,
        rawOverride = rawOverride,
      ).onFailure { return it.message ?: "Invalid raw OpenVPN config" }
    }
    LogStore.i("Config", "Updated config '${newName.trim()}'")
    _uiMessage.value = "Updated '${newName.trim()}'"
    return null
  }

  fun saveProxySettings(
    address: String,
    portText: String,
    checkUrlText: String,
    username: String,
    password: String,
    silent: Boolean = false,
  ): String? {
    val trimmedAddr = address.trim()
    if (trimmedAddr.isEmpty()) {
      return "Listening address cannot be empty"
    }
    val validAddr = runCatching { InetAddress.getByName(trimmedAddr) }.isSuccess
    if (!validAddr) {
      return "Invalid IP address or hostname"
    }
    val port = portText.trim().toIntOrNull()
    if (port == null || port !in 1..65535) {
      return "Port must be between 1 and 65535"
    }
    val trimmedUrl = checkUrlText.trim()
    val validUrl = runCatching {
      val uri = URI(trimmedUrl)
      (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && !uri.host.isNullOrBlank()
    }.getOrDefault(false)
    if (!validUrl) {
      return "Check URL must be a valid http:// or https:// URL"
    }
    val trimmedUser = username.trim()
    if (trimmedUser.isEmpty() != password.isEmpty()) {
      return "Enter both SOCKS5 username and password, or leave both blank to disable authentication"
    }
    if (trimmedUser.toByteArray(Charsets.UTF_8).size > 255) {
      return "SOCKS5 username must be at most 255 bytes"
    }
    if (password.toByteArray(Charsets.UTF_8).size > 255) {
      return "SOCKS5 password must be at most 255 bytes"
    }
    repository.updateProxySettings(trimmedAddr, port, trimmedUrl, trimmedUser, password)
    EngineStateHolder.update { it.copy(socksEndpoint = "$trimmedAddr:$port") }
    if (!silent) {
      val authStatus = if (trimmedUser.isNotEmpty()) "auth=enabled ($trimmedUser)" else "auth=disabled"
      LogStore.i("Settings", "Updated SOCKS5 listen endpoint to $trimmedAddr:$port ($authStatus), checkUrl=$trimmedUrl")
    }
    return null
  }

  fun setVpnMode(enabled: Boolean) {
    repository.setVpnMode(enabled)
    LogStore.i("Settings", if (enabled) "Switched to VPN Mode (device-wide)" else "Switched to Proxy Mode (chainable)")
  }

  fun setConnectionMode(mode: ConnectionMode) {
    repository.setConnectionMode(mode)
    LogStore.i("Settings", "Connection mode set to ${mode.label}")
  }

  fun setSplitTunnelMode(mode: SplitTunnelMode) {
    repository.setSplitTunnelMode(mode)
    LogStore.i("SplitTunnel", "Split tunneling mode set to ${mode.label}")
  }

  fun toggleSplitTunnelPackage(packageName: String) {
    repository.toggleSplitTunnelPackage(packageName)
  }

  fun clearSplitTunnelPackages() {
    repository.clearSplitTunnelPackages()
    LogStore.i("SplitTunnel", "Cleared selected split tunneling apps")
  }

  fun setAetherEnabled(enabled: Boolean) {
    repository.setAetherEnabled(enabled)
    LogStore.i("Aether", if (enabled) "Aether Core chaining enabled" else "Aether Core chaining disabled")
  }

  fun saveAetherSettings(settings: AetherSettings, silent: Boolean = false) {
    repository.updateAetherSettings(settings)
    if (!silent) {
      LogStore.i("Aether", "Saved Aether settings (mode=${settings.connectionMode.id}, proto=${settings.protocol}, scan=${settings.scanMode}, noize=${settings.noizeProfile}, nat64=${settings.nat64}, psiphon=${settings.psiphonMode})")
      _uiMessage.value = "Aether settings saved"
    }
  }

  fun generateWarpKeys() {
    val pair = WarpKeyGenerator.generateMasqueKeyPair()
    val updated = aetherSettings.value.copy(
      warpPublicKey = pair.publicKeyBase64,
      warpPrivateKey = pair.privateKeyPem,
    )
    repository.updateAetherSettings(updated)
    LogStore.i("Aether", "Generated new ECDSA P-256 WARP MASQUE keypair")
    _uiMessage.value = "Generated new WARP MASQUE keypair"
  }

  fun registerAetherIdentity() {
    if (_isRegisteringAether.value) return
    _isRegisteringAether.value = true
    viewModelScope.launch(Dispatchers.IO) {
      val manager = AetherProcessManager(getApplication())
      val result = manager.registerMasqueIdentity(aetherSettings.value)
      result.onSuccess { devId ->
        val updated = aetherSettings.value.copy(deviceId = devId)
        repository.updateAetherSettings(updated)
        _uiMessage.value = "WARP identity registered ($devId)"
      }.onFailure { err ->
        val msg = err.message ?: "WARP registration failed"
        LogStore.e("Aether", msg)
        _uiMessage.value = msg
      }
      _isRegisteringAether.value = false
    }
  }

  fun checkConnection() {
    if (_isCheckingConnection.value) return
    val endpoint = engineStatus.value.socksEndpoint
    val lastColon = endpoint.lastIndexOf(':')
    if (lastColon <= 0) return
    val host = endpoint.substring(0, lastColon)
    val port = endpoint.substring(lastColon + 1).toIntOrNull() ?: return
    val settings = proxySettings.value
    val checkUrl = settings.checkUrl

    _isCheckingConnection.value = true
    _connectionCheckResult.value = null
    viewModelScope.launch(Dispatchers.IO) {
      val res = ConnectivityChecker.checkViaSocks5(
        proxyHost = host,
        proxyPort = port,
        urlString = checkUrl,
        username = settings.username,
        password = settings.password,
      )
      _connectionCheckResult.value = res
      _isCheckingConnection.value = false
    }
  }

  fun clearConnectionCheck() {
    _connectionCheckResult.value = null
  }

  fun clearLogs() {
    LogStore.clear()
  }

  fun exportLogsText(): String = LogStore.exportText()

  fun consumeUiMessage() {
    _uiMessage.value = null
  }

  fun getSelectedProfile(): OvpnProfile? {
    val id = selectedProfileId.value ?: return profiles.value.firstOrNull()
    return profiles.value.firstOrNull { it.id == id }
  }

  fun readRawConfig(profile: OvpnProfile): String? = repository.readRawConfig(profile)

  fun getCredentialsForConnection(profileId: String): Pair<String, String>? =
    repository.getCredentialsForConnection(profileId)

  private fun resolveDisplayName(uri: Uri): String? {
    val resolver = getApplication<Application>().contentResolver
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
      if (cursor.moveToFirst()) {
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0) return cursor.getString(idx)
      }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
  }
}
