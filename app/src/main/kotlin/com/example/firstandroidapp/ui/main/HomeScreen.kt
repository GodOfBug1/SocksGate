package com.example.firstandroidapp.ui.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import com.example.firstandroidapp.R
import com.example.firstandroidapp.data.AetherSettings
import com.example.firstandroidapp.data.EngineState
import com.example.firstandroidapp.data.EngineStatus
import com.example.firstandroidapp.data.OvpnProfile
import com.example.firstandroidapp.data.ProxySettings
import com.example.firstandroidapp.ui.CredentialPromptState
import com.example.firstandroidapp.vpn.ConnectionCheckResult

@Composable
fun HomeScreen(
  profiles: List<OvpnProfile>,
  selectedProfileId: String?,
  proxySettings: ProxySettings,
  aetherSettings: AetherSettings,
  engineStatus: EngineStatus,
  pendingPrompt: CredentialPromptState?,
  connectionCheckResult: ConnectionCheckResult?,
  isCheckingConnection: Boolean,
  onLoadConfigClick: () -> Unit,
  onSelectProfile: (String) -> Unit,
  onEditCredentials: (OvpnProfile) -> Unit,
  onDeleteProfile: (String) -> Unit,
  onToggleVpnMode: (Boolean) -> Unit,
  onToggleAether: (Boolean) -> Unit,
  onStartStopClick: () -> Unit,
  onCheckConnectionClick: () -> Unit,
  onSubmitCredentials: (profileId: String, username: String, password: String, saveForNext: Boolean) -> Unit,
  onDismissCredentials: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier
      .fillMaxSize()
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    EngineControlCard(
      engineStatus = engineStatus,
      proxySettings = proxySettings,
      aetherSettings = aetherSettings,
      selectedProfile = profiles.firstOrNull { it.id == selectedProfileId },
      connectionCheckResult = connectionCheckResult,
      isCheckingConnection = isCheckingConnection,
      onToggleVpnMode = onToggleVpnMode,
      onToggleAether = onToggleAether,
      onStartStopClick = onStartStopClick,
      onCheckConnectionClick = onCheckConnectionClick,
    )

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = "Imported Configs (${profiles.size})",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      FilledTonalButton(onClick = onLoadConfigClick) {
        Icon(
          painter = painterResource(R.drawable.ic_upload_file),
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text("Load .ovpn")
      }
    }

    if (profiles.isEmpty()) {
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
          containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        ),
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            painter = painterResource(R.drawable.ic_vpn),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(36.dp),
          )
          Text(
            text = "No OpenVPN configs imported yet",
            style = MaterialTheme.typography.titleSmall,
          )
          Text(
            text = "Tap \"Load .ovpn\" above to import an OpenVPN profile, enter your username & password, and start the SOCKS5 tunnel.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    } else {
      LazyColumn(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        items(profiles, key = { it.id }) { profile ->
          ProfileCard(
            profile = profile,
            isSelected = profile.id == selectedProfileId,
            isEngineBusy = engineStatus.state == EngineState.CONNECTED ||
              engineStatus.state == EngineState.CONNECTING,
            onSelect = { onSelectProfile(profile.id) },
            onEditCredentials = { onEditCredentials(profile) },
            onDelete = { onDeleteProfile(profile.id) },
          )
        }
      }
    }
  }

  if (pendingPrompt != null) {
    CredentialsDialog(
      prompt = pendingPrompt,
      onConfirm = { user, pass, save ->
        onSubmitCredentials(pendingPrompt.profileId, user, pass, save)
      },
      onDismiss = onDismissCredentials,
    )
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
    EngineState.DISCONNECTED -> "Disconnected"
    EngineState.CONNECTING -> "Connecting..."
    EngineState.CONNECTED -> "Connected"
    EngineState.DISCONNECTING -> "Disconnecting..."
    EngineState.ERROR -> "Error"
  }

  val statusColor = when (engineStatus.state) {
    EngineState.CONNECTED -> MaterialTheme.colorScheme.primary
    EngineState.CONNECTING, EngineState.DISCONNECTING -> MaterialTheme.colorScheme.tertiary
    EngineState.ERROR -> MaterialTheme.colorScheme.error
    EngineState.DISCONNECTED -> MaterialTheme.colorScheme.outline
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
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "OpenVPN + SOCKS5 Engine",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
          )
          Text(
            text = engineStatus.stageLabel ?: (selectedProfile?.name ?: "No profile selected"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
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
              "OpenVPN → Aether (${aetherSettings.protocol.uppercase()}) → SOCKS5"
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
            Text("Checking ${proxySettings.checkUrl}...")
          } else {
            Text("Check Connection (${proxySettings.checkUrl})")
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
private fun ProfileCard(
  profile: OvpnProfile,
  isSelected: Boolean,
  isEngineBusy: Boolean,
  onSelect: () -> Unit,
  onEditCredentials: () -> Unit,
  onDelete: () -> Unit,
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(enabled = !isEngineBusy, onClick = onSelect),
    border = if (isSelected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
    colors = CardDefaults.cardColors(
      containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
      } else {
        MaterialTheme.colorScheme.surfaceContainerLow
      },
    ),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 8.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      RadioButton(
        selected = isSelected,
        onClick = { if (!isEngineBusy) onSelect() },
        enabled = !isEngineBusy,
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = profile.name,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = "${profile.protocol.uppercase()} ${profile.remoteHost}:${profile.remotePort} • ${profile.cipher}",
          style = MaterialTheme.typography.bodySmall,
          fontFamily = FontFamily.Monospace,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        val authText = when {
          profile.saveCredentials && profile.savedUsername.isNotEmpty() ->
            "Saved credentials (${profile.savedUsername})"
          profile.requiresAuth -> "Prompts for credentials"
          else -> "Certificate / optional credentials"
        }
        Text(
          text = authText,
          style = MaterialTheme.typography.labelSmall,
          color = if (profile.saveCredentials) {
            MaterialTheme.colorScheme.primary
          } else {
            MaterialTheme.colorScheme.onSurfaceVariant
          },
        )
      }
      IconButton(onClick = onEditCredentials) {
        Icon(
          painter = painterResource(R.drawable.ic_key),
          contentDescription = "Credentials",
        )
      }
      IconButton(onClick = onDelete, enabled = !isEngineBusy) {
        Icon(
          painter = painterResource(R.drawable.ic_delete),
          contentDescription = "Delete config",
          tint = if (!isEngineBusy) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
        )
      }
    }
  }
}

@Composable
private fun CredentialsDialog(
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
