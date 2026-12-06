package com.example.firstandroidapp.ui.configs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.firstandroidapp.R
import com.example.firstandroidapp.data.EngineState
import com.example.firstandroidapp.data.EngineStatus
import com.example.firstandroidapp.data.OvpnProfile

@Composable
fun OvpnConfigsScreen(
  profiles: List<OvpnProfile>,
  selectedProfileId: String?,
  engineStatus: EngineStatus,
  onLoadConfigClick: () -> Unit,
  onSelectProfile: (String) -> Unit,
  onReadRawConfig: (OvpnProfile) -> String?,
  onEditConfig: (
    profileId: String,
    newName: String,
    newHost: String,
    portText: String,
    newProtocol: String,
    newCipher: String,
    rawOverride: String?,
  ) -> String?,
  onEditCredentials: (OvpnProfile) -> Unit,
  onDeleteProfile: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  var profileToDelete by remember { mutableStateOf<OvpnProfile?>(null) }
  var profileToEdit by remember { mutableStateOf<OvpnProfile?>(null) }
  val isEngineBusy = engineStatus.state == EngineState.CONNECTED ||
    engineStatus.state == EngineState.CONNECTING

  Column(
    modifier = modifier
      .fillMaxSize()
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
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
            painter = painterResource(R.drawable.ic_configs),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(36.dp),
          )
          Text(
            text = "No OpenVPN configs imported yet",
            style = MaterialTheme.typography.titleSmall,
          )
          Text(
            text = "Tap \"Load .ovpn\" above to import an OpenVPN profile, enter your username & password, then return Home to start the engine.",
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
            isEngineBusy = isEngineBusy,
            onSelect = { onSelectProfile(profile.id) },
            onEditConfig = { profileToEdit = profile },
            onEditCredentials = { onEditCredentials(profile) },
            onDelete = { profileToDelete = profile },
          )
        }
      }
    }
  }

  if (profileToDelete != null) {
    val target = profileToDelete!!
    AlertDialog(
      onDismissRequest = { profileToDelete = null },
      title = { Text("Delete Config") },
      text = {
        Text("Are you sure you want to delete \"${target.name}\"?")
      },
      confirmButton = {
        Button(
          onClick = {
            onDeleteProfile(target.id)
            profileToDelete = null
          },
          colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
        ) {
          Text("Delete")
        }
      },
      dismissButton = {
        TextButton(onClick = { profileToDelete = null }) {
          Text("Cancel")
        }
      },
    )
  }

  if (profileToEdit != null) {
    val target = profileToEdit!!
    EditConfigDialog(
      profile = target,
      initialRawConfig = remember(target.id) { onReadRawConfig(target).orEmpty() },
      onSave = { name, host, portText, proto, cipher, rawOverride ->
        val err = onEditConfig(target.id, name, host, portText, proto, cipher, rawOverride)
        if (err == null) {
          profileToEdit = null
        }
        err
      },
      onDismiss = { profileToEdit = null },
    )
  }
}

@Composable
private fun ProfileCard(
  profile: OvpnProfile,
  isSelected: Boolean,
  isEngineBusy: Boolean,
  onSelect: () -> Unit,
  onEditConfig: () -> Unit,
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
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.14f)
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
      IconButton(onClick = onEditConfig, enabled = !isEngineBusy) {
        Icon(
          painter = painterResource(R.drawable.ic_edit),
          contentDescription = "Edit config",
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
private fun EditConfigDialog(
  profile: OvpnProfile,
  initialRawConfig: String,
  onSave: (
    name: String,
    host: String,
    portText: String,
    protocol: String,
    cipher: String,
    rawOverride: String?,
  ) -> String?,
  onDismiss: () -> Unit,
) {
  var name by remember(profile.id) { mutableStateOf(profile.name) }
  var host by remember(profile.id) { mutableStateOf(profile.remoteHost) }
  var portText by remember(profile.id) { mutableStateOf(profile.remotePort.toString()) }
  var protocol by remember(profile.id) { mutableStateOf(profile.protocol) }
  var cipher by remember(profile.id) { mutableStateOf(profile.cipher) }
  var editRawMode by remember(profile.id) { mutableStateOf(false) }
  var rawText by remember(profile.id) { mutableStateOf(initialRawConfig) }
  var errorText by remember { mutableStateOf<String?>(null) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Edit OpenVPN Config") },
    text = {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        OutlinedTextField(
          value = name,
          onValueChange = {
            name = it
            errorText = null
          },
          label = { Text("Profile Name") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text("Edit raw .ovpn text", style = MaterialTheme.typography.bodySmall)
          Switch(
            checked = editRawMode,
            onCheckedChange = {
              editRawMode = it
              errorText = null
            },
          )
        }
        if (!editRawMode) {
          OutlinedTextField(
            value = host,
            onValueChange = {
              host = it
              errorText = null
            },
            label = { Text("Remote Host / IP") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )
          OutlinedTextField(
            value = portText,
            onValueChange = { input ->
              if (input.all { it.isDigit() } && input.length <= 5) {
                portText = input
                errorText = null
              }
            },
            label = { Text("Remote Port") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
          )
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
              selected = protocol.equals("udp", ignoreCase = true),
              onClick = { protocol = "udp" },
              label = { Text("UDP") },
            )
            FilterChip(
              selected = protocol.equals("tcp", ignoreCase = true),
              onClick = { protocol = "tcp" },
              label = { Text("TCP") },
            )
          }
          OutlinedTextField(
            value = cipher,
            onValueChange = { cipher = it },
            label = { Text("Cipher") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )
        } else {
          OutlinedTextField(
            value = rawText,
            onValueChange = {
              rawText = it
              errorText = null
            },
            label = { Text("Raw .ovpn Config") },
            minLines = 6,
            maxLines = 12,
            modifier = Modifier.fillMaxWidth(),
          )
        }
        if (errorText != null) {
          Text(
            text = errorText!!,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
          )
        }
      }
    },
    confirmButton = {
      Button(
        onClick = {
          errorText = onSave(
            name,
            host,
            portText,
            protocol,
            cipher,
            if (editRawMode) rawText else null,
          )
        },
      ) {
        Text("Save")
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text("Cancel")
      }
    },
  )
}
