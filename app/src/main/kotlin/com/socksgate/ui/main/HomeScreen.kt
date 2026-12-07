package com.socksgate.ui.main

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.socksgate.R
import com.socksgate.data.AetherSettings
import com.socksgate.data.EngineState
import com.socksgate.data.EngineStatus
import com.socksgate.data.OvpnProfile
import com.socksgate.data.ProxySettings
import com.socksgate.ui.CredentialPromptState
import com.socksgate.vpn.ConnectionCheckResult

@Composable
fun HomeScreen(
  selectedProfile: OvpnProfile?,
  profileCount: Int,
  proxySettings: ProxySettings,
  aetherSettings: AetherSettings,
  engineStatus: EngineStatus,
  connectionCheckResult: ConnectionCheckResult?,
  isCheckingConnection: Boolean,
  onOpenConfigsClick: () -> Unit,
  onToggleVpnMode: (Boolean) -> Unit,
  onToggleAether: (Boolean) -> Unit,
  onStartStopClick: () -> Unit,
  onCheckConnectionClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    EngineControlCard(
      engineStatus = engineStatus,
      proxySettings = proxySettings,
      aetherSettings = aetherSettings,
      selectedProfile = selectedProfile,
      connectionCheckResult = connectionCheckResult,
      isCheckingConnection = isCheckingConnection,
      onToggleVpnMode = onToggleVpnMode,
      onToggleAether = onToggleAether,
      onStartStopClick = onStartStopClick,
      onCheckConnectionClick = onCheckConnectionClick,
    )

    ActiveProfileCard(
      selectedProfile = selectedProfile,
      profileCount = profileCount,
      onOpenConfigsClick = onOpenConfigsClick,
    )
  }
}

@Composable
private fun ActiveProfileCard(
  selectedProfile: OvpnProfile?,
  profileCount: Int,
  onOpenConfigsClick: () -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        painter = painterResource(R.drawable.ic_configs),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(26.dp),
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "Active OpenVPN Config",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (selectedProfile != null) {
          Text(
            text = selectedProfile.name,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${selectedProfile.protocol.uppercase()} ${selectedProfile.remoteHost}:${selectedProfile.remotePort} • ${selectedProfile.cipher}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        } else {
          Text(
            text = if (profileCount == 0) "No OpenVPN configs imported" else "No config selected",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      FilledTonalButton(onClick = onOpenConfigsClick) {
        Text(if (profileCount == 0) "Import" else "Configs")
      }
    }
  }
}

@Composable
private fun EngineControlCard(
  engineStatus: EngineStatus,
  proxySettings: ProxySettings,
  aetherSettings: AetherSettings,
  selectedProfile: OvpnProfile?,
  connectionCheckResult: ConnectionCheckResult?,
  isCheckingConnection: Boolean,
  onToggleVpnMode: (Boolean) -> Unit,
  onToggleAether: (Boolean) -> Unit,
  onStartStopClick: () -> Unit,
  onCheckConnectionClick: () -> Unit,
) {
  val isRunning = engineStatus.state == EngineState.CONNECTED ||
    engineStatus.state == EngineState.CONNECTING ||
    engineStatus.state == EngineState.DISCONNECTING

  val statusLabel = when (engineStatus.state) {
    EngineState.CONNECTED -> "Connected"
    EngineState.CONNECTING, EngineState.DISCONNECTING -> "Connecting"
    EngineState.DISCONNECTED, EngineState.ERROR -> "Disconnected"
  }

  val statusColor = when (engineStatus.state) {
    EngineState.CONNECTED -> MaterialTheme.colorScheme.primary
    EngineState.CONNECTING, EngineState.DISCONNECTING -> MaterialTheme.colorScheme.secondary
    EngineState.DISCONNECTED, EngineState.ERROR -> MaterialTheme.colorScheme.outline
  }

  val displayEndpoint = if (isRunning) {
    engineStatus.socksEndpoint
  } else {
    "${proxySettings.listenAddress}:${proxySettings.listenPort}"
  }

  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = "SocksGate Engine",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
        )
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Surface(
            color = statusColor.copy(alpha = 0.15f),
            shape = RoundedCornerShape(50),
          ) {
            Text(
              text = statusLabel,
              color = statusColor,
              style = MaterialTheme.typography.labelMedium,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            )
          }
          val statusDetail = when (engineStatus.state) {
            EngineState.CONNECTING, EngineState.DISCONNECTING ->
              engineStatus.stageLabel ?: "Connecting..."
            EngineState.CONNECTED ->
              engineStatus.stageLabel ?: (selectedProfile?.name ?: "Connected")
            EngineState.DISCONNECTED, EngineState.ERROR ->
              selectedProfile?.name ?: "No profile selected"
          }
          Text(
            text = statusDetail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column {
          Text(
            text = "SOCKS5 Proxy",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = "socks5://$displayEndpoint",
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
          )
        }
        if (engineStatus.tunnelIp != null) {
          Column(horizontalAlignment = Alignment.End) {
            Text(
              text = "Tunnel IP",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
              text = engineStatus.tunnelIp,
              style = MaterialTheme.typography.bodyMedium,
              fontFamily = FontFamily.Monospace,
            )
          }
        }
      }

      if (engineStatus.state == EngineState.CONNECTED) {
        Text(
          text = "Active SOCKS5 connections: ${engineStatus.activeConnections}  •  " +
            "Rx ${formatBytes(engineStatus.bytesIn)} / Tx ${formatBytes(engineStatus.bytesOut)}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      if (engineStatus.state == EngineState.ERROR && !engineStatus.errorMessage.isNullOrBlank()) {
        Text(
          text = engineStatus.errorMessage,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.error,
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = if (proxySettings.vpnMode) "VPN Mode (Device-wide)" else "Proxy Mode (Chainable SOCKS5)",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
          )
          Text(
            text = if (proxySettings.vpnMode) {
              "Routes all device traffic via Android VpnService"
            } else {
              "No VpnService created; safe to chain in another VPN app"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(
          checked = proxySettings.vpnMode,
          onCheckedChange = onToggleVpnMode,
          enabled = !isRunning,
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Use Aether Core (WARP MASQUE)",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
          )
          Text(
            text = if (aetherSettings.enabled) {
              when (aetherSettings.psiphonMode.lowercase()) {
                "chain" -> "OpenVPN → WARP → Psiphon → SOCKS5"
                "reverse" -> "OpenVPN → Psiphon → WARP → SOCKS5"
                "only" -> "OpenVPN → Psiphon → SOCKS5"
                else -> "OpenVPN → Aether (${aetherSettings.protocol.uppercase()}) → SOCKS5"
              }
            } else {
              "OpenVPN → SOCKS5 directly"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(
          checked = aetherSettings.enabled,
          onCheckedChange = onToggleAether,
          enabled = !isRunning,
        )
      }

      Button(
        onClick = onStartStopClick,
        enabled = isRunning || selectedProfile != null,
        colors = if (isRunning) {
          ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
        } else {
          ButtonDefaults.buttonColors()
        },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Icon(
          painter = painterResource(if (isRunning) R.drawable.ic_stop else R.drawable.ic_play),
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(if (isRunning) "Stop Engine" else "Start Engine")
      }

      if (engineStatus.state == EngineState.CONNECTED) {
        OutlinedButton(
          onClick = onCheckConnectionClick,
          enabled = !isCheckingConnection,
          modifier = Modifier.fillMaxWidth(),
        ) {
          if (isCheckingConnection) {
            CircularProgressIndicator(
              modifier = Modifier.size(16.dp),
              strokeWidth = 2.dp,
            )
            Spacer(Modifier.width(8.dp))
            Text("Checking...")
          } else {
            Text("Check Connection")
          }
        }

        if (connectionCheckResult != null) {
          Text(
            text = connectionCheckResult.message,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = if (connectionCheckResult.success) {
              MaterialTheme.colorScheme.primary
            } else {
              MaterialTheme.colorScheme.error
            },
          )
        }
      }
    }
  }
}

@Composable
internal fun CredentialsDialog(
  prompt: CredentialPromptState,
  onConfirm: (username: String, password: String, saveForNext: Boolean) -> Unit,
  onDismiss: () -> Unit,
) {
  var username by remember(prompt.profileId) { mutableStateOf(prompt.initialUsername) }
  var password by remember(prompt.profileId) { mutableStateOf(prompt.initialPassword) }
  var saveForNext by remember(prompt.profileId) { mutableStateOf(prompt.initialSave) }
  var showPassword by remember { mutableStateOf(false) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(text = "OpenVPN Credentials")
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = "Profile: ${prompt.profileName}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
          value = username,
          onValueChange = { username = it },
          label = { Text("Username") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = password,
          onValueChange = { password = it },
          label = { Text("Password") },
          singleLine = true,
          visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
          trailingIcon = {
            TextButton(onClick = { showPassword = !showPassword }) {
              Text(if (showPassword) "Hide" else "Show")
            }
          },
          modifier = Modifier.fillMaxWidth(),
        )
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .clickable { saveForNext = !saveForNext },
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Checkbox(
            checked = saveForNext,
            onCheckedChange = { saveForNext = it },
          )
          Box(modifier = Modifier.padding(start = 4.dp)) {
            Text(
              text = "Save username and password for next connection",
              style = MaterialTheme.typography.bodySmall,
            )
          }
        }
      }
    },
    confirmButton = {
      Button(onClick = { onConfirm(username, password, saveForNext) }) {
        Text(if (prompt.startAfterSave) "Save & Connect" else "Save")
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text("Cancel")
      }
    },
  )
}

private fun formatBytes(bytes: Long): String = when {
  bytes < 1024 -> "${bytes}B"
  bytes < 1024 * 1024 -> "${bytes / 1024}KB"
  else -> String.format("%.1fMB", bytes / (1024.0 * 1024.0))
}
