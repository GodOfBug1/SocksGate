package com.example.firstandroidapp.ui.settings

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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.firstandroidapp.data.ProxySettings

@Composable
fun SettingsScreen(
  proxySettings: ProxySettings,
  isEngineRunning: Boolean,
  onSaveSettings: (address: String, portText: String, checkUrlText: String) -> String?,
  onSavedSuccess: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var address by remember(proxySettings.listenAddress) { mutableStateOf(proxySettings.listenAddress) }
  var portText by remember(proxySettings.listenPort) { mutableStateOf(proxySettings.listenPort.toString()) }
  var checkUrl by remember(proxySettings.checkUrl) { mutableStateOf(proxySettings.checkUrl) }
  var errorText by remember { mutableStateOf<String?>(null) }

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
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
          text = "Configure the local address and port where the OpenVPN tunnel is exposed over SOCKS5.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
          value = address,
          onValueChange = {
            address = it
            errorText = null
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
              errorText = null
            },
            label = { Text("127.0.0.1 (Local)") },
          )
          AssistChip(
            onClick = {
              address = "0.0.0.0"
              errorText = null
            },
            label = { Text("0.0.0.0 (LAN)") },
          )
        }

        OutlinedTextField(
          value = portText,
          onValueChange = { input ->
            if (input.all { it.isDigit() } && input.length <= 5) {
              portText = input
              errorText = null
            }
          },
          label = { Text("Listening Port") },
          placeholder = { Text("1080") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = checkUrl,
          onValueChange = {
            checkUrl = it
            errorText = null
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

        Button(
          onClick = {
            val validationError = onSaveSettings(address, portText, checkUrl)
            if (validationError != null) {
              errorText = validationError
            } else {
              errorText = null
              onSavedSuccess()
            }
          },
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text("Save Settings")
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
      }
    }
  }
}
