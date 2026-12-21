package com.socksgate.ui.about

import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.socksgate.R

private data class OpenSourceCredit(
  val name: String,
  val description: String,
  val license: String,
  val url: String,
)

private val openSourceCredits = listOf(
  OpenSourceCredit(
    name = "schwabe/ics-openvpn",
    description = "OpenVPN for Android native OpenVPN core binaries (libovpnexec.so & libopenvpn.so).",
    license = "GPL-2.0",
    url = "https://github.com/schwabe/ics-openvpn",
  ),
  OpenSourceCredit(
    name = "CluvexStudio/Aether",
    description = "Rust userspace WARP core built around MASQUE over HTTP/3 and HTTP/2.",
    license = "Open Source",
    url = "https://github.com/CluvexStudio/Aether",
  ),
  OpenSourceCredit(
    name = "Google gVisor netstack",
    description = "Userspace TCP/IP network stack powering the native SOCKS5 tunnel proxy (libnetstack.so).",
    license = "Apache-2.0",
    url = "https://github.com/google/gvisor",
  ),
  OpenSourceCredit(
    name = "OpenSSL",
    description = "TLS and cryptography library bundled with the OpenVPN native core.",
    license = "Apache-2.0",
    url = "https://github.com/openssl/openssl",
  ),
  OpenSourceCredit(
    name = "Jetpack Compose & Material 3",
    description = "Modern declarative Android UI toolkit and Material Design components.",
    license = "Apache-2.0",
    url = "https://developer.android.com/jetpack/compose",
  ),
  OpenSourceCredit(
    name = "Kotlin & Coroutines",
    description = "Primary application language and asynchronous runtime.",
    license = "Apache-2.0",
    url = "https://github.com/JetBrains/kotlin",
  ),
)

@Composable
fun AboutScreen(
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val uriHandler = LocalUriHandler.current

  val versionLabel = remember(context) {
    val pkgInfo = runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
          context.packageName,
          PackageManager.PackageInfoFlags.of(0),
        )
      } else {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0)
      }
    }.getOrNull()
    val name = pkgInfo?.versionName ?: "1.0.5"
    "Version $name"
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .padding(horizontal = 16.dp, vertical = 12.dp),
  ) {
    Column(
      modifier = Modifier
        .weight(1f)
        .verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      // Brand Header Card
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
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Image(
              painter = painterResource(R.drawable.ic_socksgate_logo),
              contentDescription = "SocksGate logo",
              modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(16.dp)),
            )
            Spacer(Modifier.width(14.dp))
            Column {
              Text(
                text = "SocksGate",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
              )
              Text(
                text = "OpenVPN to Local SOCKS5 Gateway",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.secondary,
              )
            }
          }
          Text(
            text = "SocksGate is an Android OpenVPN client that exposes the VPN tunnel through a local SOCKS5 proxy without taking Android's VpnService slot, so other proxy or VPN apps can chain through it—with optional Aether WARP MASQUE chaining and device-wide VPN Mode.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      // GitHub Repository Card
      Card(
        modifier = Modifier
          .fillMaxWidth()
          .clickable { uriHandler.openUri("https://github.com/GodOfBug1/SocksGate") },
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
            text = "GitHub Repository",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
          Text(
            text = "https://github.com/GodOfBug1/SocksGate",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.primary,
            textDecoration = TextDecoration.Underline,
          )
          Text(
            text = "An Android OpenVPN client that exposes the connection through local SOCKS5 proxy",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      // Open Source Projects Card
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
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Text(
            text = "Open-Source Projects Used",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
          openSourceCredits.forEachIndexed { index, credit ->
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .clickable { uriHandler.openUri(credit.url) }
                .padding(vertical = 4.dp),
              verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = credit.name,
                  style = MaterialTheme.typography.bodyMedium,
                  fontWeight = FontWeight.SemiBold,
                  color = MaterialTheme.colorScheme.primary,
                )
                Text(
                  text = credit.license,
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.secondary,
                )
              }
              Text(
                text = credit.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              Text(
                text = credit.url,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.outline,
              )
            }
            if (index < openSourceCredits.lastIndex) {
              HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
          }
        }
      }

      // License Card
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
            text = "License",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
          Text(
            text = "GNU Affero General Public License v3.0 (AGPL-3.0)",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = "Free and open-source software; you can redistribute and/or modify it under the terms of the GNU AGPL v3 or later.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      Spacer(Modifier.height(4.dp))
    }

    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
    Text(
      text = "SocksGate • $versionLabel",
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
      modifier = Modifier
        .fillMaxWidth()
        .padding(bottom = 4.dp),
    )
  }
}
