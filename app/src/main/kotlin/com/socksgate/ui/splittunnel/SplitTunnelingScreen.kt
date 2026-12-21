package com.socksgate.ui.splittunnel

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.socksgate.data.SplitTunnelMode
import com.socksgate.data.SplitTunnelSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class InstalledAppItem(
  val appName: String,
  val packageName: String,
  val isSystemApp: Boolean,
)

@Composable
fun SplitTunnelingScreen(
  splitSettings: SplitTunnelSettings,
  vpnModeEnabled: Boolean,
  isEngineRunning: Boolean,
  onSelectMode: (SplitTunnelMode) -> Unit,
  onTogglePackage: (String) -> Unit,
  onClearSelection: () -> Unit,
  onOpenSettingsClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val pm = context.packageManager

  var installedApps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }
  var isLoading by remember { mutableStateOf(true) }
  var searchQuery by remember { mutableStateOf("") }
  var showSystemApps by remember { mutableStateOf(false) }

  LaunchedEffect(Unit) {
    val loaded = withContext(Dispatchers.IO) {
      runCatching {
        pm.getInstalledApplications(0)
          .asSequence()
          .filter { it.packageName != context.packageName }
          .map { info ->
            val label = runCatching { pm.getApplicationLabel(info).toString() }
              .getOrDefault(info.packageName)
              .ifBlank { info.packageName }
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
              (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            InstalledAppItem(
              appName = label,
              packageName = info.packageName,
              isSystemApp = isSystem,
            )
          }
          .toList()
      }.getOrDefault(emptyList())
    }
    installedApps = loaded
    isLoading = false
  }

  val filteredApps = remember(installedApps, searchQuery, showSystemApps, splitSettings.selectedPackages) {
    val q = searchQuery.trim().lowercase()
    installedApps
      .asSequence()
      .filter { app ->
        showSystemApps || !app.isSystemApp || splitSettings.selectedPackages.contains(app.packageName)
      }
      .filter { app ->
        q.isEmpty() ||
          app.appName.lowercase().contains(q) ||
          app.packageName.lowercase().contains(q)
      }
      .sortedWith(
        compareByDescending<InstalledAppItem> { splitSettings.selectedPackages.contains(it.packageName) }
          .thenBy { it.appName.lowercase() }
          .thenBy { it.packageName }
      )
      .toList()
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    if (!vpnModeEnabled) {
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
          containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
      ) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(14.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "VPN Mode required",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
              text = "Split Tunneling only works in VPN Mode. Enable VPN Mode in Settings to apply these rules.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
          }
          FilledTonalButton(onClick = onOpenSettingsClick) {
            Text("Settings")
          }
        }
      }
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
          .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = "Split Tunneling Mode",
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.Bold,
        )

        val options = listOf(
          SplitTunnelMode.OFF to "All device apps pass through Android VPN",
          SplitTunnelMode.INCLUDE to "Only selected apps pass through Android VPN",
          SplitTunnelMode.EXCLUDE to "Selected apps bypass Android VPN",
        )
        options.forEach { (mode, description) ->
          val selected = splitSettings.mode == mode
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clickable { onSelectMode(mode) }
              .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            RadioButton(
              selected = selected,
              onClick = { onSelectMode(mode) },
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

        if (isEngineRunning && vpnModeEnabled) {
          Text(
            text = "Restart engine to apply split tunneling changes to the active VPN tunnel.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.padding(top = 2.dp),
          )
        }
      }
    }

    OutlinedTextField(
      value = searchQuery,
      onValueChange = { searchQuery = it },
      label = { Text("Search by app name or package name") },
      placeholder = { Text("e.g. Chrome or com.android.chrome") },
      singleLine = true,
      trailingIcon = {
        if (searchQuery.isNotEmpty()) {
          TextButton(onClick = { searchQuery = "" }) {
            Text("Clear")
          }
        }
      },
      modifier = Modifier.fillMaxWidth(),
    )

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Switch(
          checked = showSystemApps,
          onCheckedChange = { showSystemApps = it },
        )
        Text(
          text = "Show system apps",
          style = MaterialTheme.typography.bodySmall,
        )
      }
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Text(
          text = "${splitSettings.selectedPackages.size} selected",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary,
        )
        if (splitSettings.selectedPackages.isNotEmpty()) {
          TextButton(onClick = onClearSelection) {
            Text("Clear all")
          }
        }
      }
    }

    when {
      isLoading -> {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
          contentAlignment = Alignment.Center,
        ) {
          CircularProgressIndicator()
        }
      }
      filteredApps.isEmpty() -> {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = if (searchQuery.isBlank()) "No apps found." else "No apps match \"$searchQuery\".",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      else -> {
        LazyColumn(
          modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        ) {
          items(filteredApps, key = { it.packageName }) { app ->
            val checked = splitSettings.selectedPackages.contains(app.packageName)
            val iconBitmap = remember(app.packageName) {
              runCatching {
                val drawable = pm.getApplicationIcon(app.packageName)
                val sizePx = 96
                val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bitmap.asImageBitmap()
              }.getOrNull()
            }
            AppRow(
              app = app,
              icon = iconBitmap,
              checked = checked,
              onToggle = { onTogglePackage(app.packageName) },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
          }
        }
      }
    }
  }
}

@Composable
private fun AppRow(
  app: InstalledAppItem,
  icon: ImageBitmap?,
  checked: Boolean,
  onToggle: () -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(onClick = onToggle)
      .padding(vertical = 8.dp, horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      modifier = Modifier.size(36.dp),
      contentAlignment = Alignment.Center,
    ) {
      if (icon != null) {
        Image(
          bitmap = icon,
          contentDescription = app.appName,
          modifier = Modifier.size(34.dp),
        )
      }
    }
    Spacer(Modifier.width(12.dp))
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = app.appName,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = app.packageName,
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    Checkbox(
      checked = checked,
      onCheckedChange = { onToggle() },
    )
  }
}
