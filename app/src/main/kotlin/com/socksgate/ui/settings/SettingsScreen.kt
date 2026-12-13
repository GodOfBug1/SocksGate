package com.socksgate.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.socksgate.data.AetherSettings
import com.socksgate.data.ConnectionMode
import com.socksgate.data.ProxySettings

@Composable
fun SettingsScreen(
  proxySettings: ProxySettings,
  aetherSettings: AetherSettings,
  isEngineRunning: Boolean,
  onToggleVpnMode: (Boolean) -> Unit,
  onSelectConnectionMode: (ConnectionMode) -> Unit,
  onAutoSaveProxySettings: (
    address: String,
    portText: String,
    checkUrlText: String,
    username: String,
    password: String,
  ) -> String?,
  modifier: Modifier = Modifier,
) {
  var address by remember { mutableStateOf(proxySettings.listenAddress) }
  var portText by remember { mutableStateOf(proxySettings.listenPort.toString()) }
  var checkUrl by remember { mutableStateOf(proxySettings.checkUrl) }
  var username by remember { mutableStateOf(proxySettings.username) }
  var password by remember { mutableStateOf(proxySettings.password) }
  var showPassword by remember { mutableStateOf(false) }
  var errorText by remember { mutableStateOf<String?>(null) }

  fun autoSaveProxy(
    nextAddress: String = address,
    nextPort: String = portText,
    nextCheckUrl: String = checkUrl,
    nextUser: String = username,
    nextPass: String = password,
  ) {
    errorText = onAutoSaveProxySettings(nextAddress, nextPort, nextCheckUrl, nextUser, nextPass)
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    // Card 1: Connection & Routing Mode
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
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = "Connection & Routing Mode",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
        )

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
            enabled = !isEngineRunning,
          )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        Text(
          text = "Connection Mode",
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
        )

        val modeOptions = listOf(
          ConnectionMode.OPENVPN_ONLY to "OpenVPN → SOCKS5 directly",
          ConnectionMode.AETHER_OVER_OPENVPN to when (aetherSettings.psiphonMode.lowercase()) {
            "chain" -> "OpenVPN → WARP → Psiphon → SOCKS5"
            "reverse" -> "OpenVPN → Psiphon → WARP → SOCKS5"
            "only" -> "OpenVPN → Psiphon → SOCKS5"
            else -> "OpenVPN → Aether (${aetherSettings.protocol.uppercase()}) → SOCKS5"
          },
          ConnectionMode.AETHER_ALONE to "Aether (${aetherSettings.protocol.uppercase()}) → SOCKS5 directly (no OpenVPN needed)",
        )

        modeOptions.forEach { (mode, description) ->
          val selected = aetherSettings.connectionMode == mode
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clickable(enabled = !isEngineRunning) { onSelectConnectionMode(mode) }
              .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            RadioButton(
              selected = selected,
              onClick = { onSelectConnectionMode(mode) },
              enabled = !isEngineRunning,
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = mode.label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
              )
              Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }

        if (isEngineRunning) {
          Text(
            text = "Stop engine to change connection or VPN mode.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
          )
        }
      }
    }

    // Card 2: SOCKS5 Proxy Listener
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
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = "SOCKS5 Proxy Listener",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
        )
        Text(
          text = "Changes save automatically. Settings take effect on the next engine start.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
          value = address,
          onValueChange = {
            address = it
            autoSaveProxy(nextAddress = it)
          },
          label = { Text("Listening Address") },
          placeholder = { Text("127.0.0.1") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AssistChip(
            onClick = {
              address = "127.0.0.1"
              autoSaveProxy(nextAddress = "127.0.0.1")
            },
            label = { Text("127.0.0.1 (Local)") },
          )
          AssistChip(
            onClick = {
              address = "0.0.0.0"
              autoSaveProxy(nextAddress = "0.0.0.0")
            },
            label = { Text("0.0.0.0 (LAN)") },
          )
        }

        OutlinedTextField(
          value = portText,
          onValueChange = { input ->
            if (input.all { it.isDigit() } && input.length <= 5) {
              portText = input
              autoSaveProxy(nextPort = input)
            }
          },
          label = { Text("Listening Port") },
          placeholder = { Text("10810") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = username,
          onValueChange = {
            username = it
            autoSaveProxy(nextUser = it)
          },
          label = { Text("SOCKS5 Username (optional)") },
          placeholder = { Text("Leave blank for no auth") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = password,
          onValueChange = {
            password = it
            autoSaveProxy(nextPass = it)
          },
          label = { Text("SOCKS5 Password (optional)") },
          placeholder = { Text("Leave blank for no auth") },
          singleLine = true,
          visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
          trailingIcon = {
            if (password.isNotEmpty()) {
              TextButton(onClick = { showPassword = !showPassword }) {
                Text(if (showPassword) "Hide" else "Show")
              }
            }
          },
          modifier = Modifier.fillMaxWidth(),
        )
        Text(
          text = "Leave both username and password blank to allow unauthenticated local connections.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
          value = checkUrl,
          onValueChange = {
            checkUrl = it
            autoSaveProxy(nextCheckUrl = it)
          },
          label = { Text("Connection Check URL") },
          placeholder = { Text("https://cp.cloudflare.com") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        if (errorText != null) {
          Text(
            text = errorText!!,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
          )
        }

        if (isEngineRunning) {
          Text(
            text = "Engine is currently running. New settings will take effect on the next engine start.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
          )
        }
      }
    }

    Card(
      modifier = Modifier.fillMaxWidth(),
      colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
      ),
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = "Current Endpoint",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
          text = "socks5://${proxySettings.listenAddress}:${proxySettings.listenPort}",
          style = MaterialTheme.typography.bodyLarge,
          fontFamily = FontFamily.Monospace,
        )
        Text(
          text = if (proxySettings.username.isNotEmpty() || proxySettings.password.isNotEmpty()) {
            "Authentication: Enabled (${proxySettings.username})"
          } else {
            "Authentication: Disabled"
          },
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}
