package com.socksgate.ui.aether

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.socksgate.data.AetherSettings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AetherSettingsScreen(
  settings: AetherSettings,
  isEngineRunning: Boolean,
  isRegistering: Boolean,
  onSaveSettings: (AetherSettings) -> Unit,
  onGenerateWarpKeys: () -> Unit,
  onRegisterIdentity: () -> Unit,
  onCopied: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  var protocol by remember(settings.protocol) { mutableStateOf(settings.protocol) }
  var useHttp2 by remember(settings.useHttp2) { mutableStateOf(settings.useHttp2) }
  var scanMode by remember(settings.scanMode) { mutableStateOf(settings.scanMode) }
  var noizeProfile by remember(settings.noizeProfile) { mutableStateOf(settings.noizeProfile) }
  var peerEndpoint by remember(settings.peerEndpoint) { mutableStateOf(settings.peerEndpoint) }
  var masqueSni by remember(settings.masqueSni) { mutableStateOf(settings.masqueSni) }
  var fragment by remember(settings.fragment) { mutableStateOf(settings.fragment) }
  var echMode by remember(settings.echMode) { mutableStateOf(settings.echMode) }
  var dnsServers by remember(settings.dnsServers) { mutableStateOf(settings.dnsServers) }
  var apiAddress by remember(settings.apiAddress) { mutableStateOf(settings.apiAddress) }
  var apiHost by remember(settings.apiHost) { mutableStateOf(settings.apiHost) }
  var quickReconnect by remember(settings.quickReconnect) { mutableStateOf(settings.quickReconnect) }

  var psiphonMode by remember(settings.psiphonMode) { mutableStateOf(settings.psiphonMode) }
  var psiphonShape by remember(settings.psiphonShape) { mutableStateOf(settings.psiphonShape) }
  var psiphonRegion by remember(settings.psiphonRegion) { mutableStateOf(settings.psiphonRegion) }
  var psiphonHttpBind by remember(settings.psiphonHttpBind) { mutableStateOf(settings.psiphonHttpBind) }
  var psiphonCdnIps by remember(settings.psiphonCdnIps) { mutableStateOf(settings.psiphonCdnIps) }
  var psiphonCdnSni by remember(settings.psiphonCdnSni) { mutableStateOf(settings.psiphonCdnSni) }
  var psiphonCdnSets by remember(settings.psiphonCdnSets) { mutableStateOf(settings.psiphonCdnSets) }
  var psiphonConfigJson by remember(settings.psiphonConfigJson) { mutableStateOf(settings.psiphonConfigJson) }

  var nat64 by remember(settings.nat64) { mutableStateOf(settings.nat64) }
  var goolPeer by remember(settings.goolPeer) { mutableStateOf(settings.goolPeer) }
  var exitLoc by remember(settings.exitLoc) { mutableStateOf(settings.exitLoc) }
  var handshakeVia by remember(settings.handshakeVia) { mutableStateOf(settings.handshakeVia) }
  var opener by remember(settings.opener) { mutableStateOf(settings.opener) }
  var insecure by remember(settings.insecure) { mutableStateOf(settings.insecure) }

  var showPrivateKey by remember { mutableStateOf(false) }

  @Suppress("DEPRECATION")
  val clipboardManager = LocalClipboardManager.current

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    // Card 1: WARP MASQUE Keypair & Registration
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
        Text(
          text = "WARP MASQUE Identity & Keys",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
        )
        Text(
          text = "Generate an ECDSA P-256 public/private keypair for MASQUE authentication or register a Cloudflare WARP device identity with Aether.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (settings.deviceId.isNotBlank()) {
          Text(
            text = "Device ID: ${settings.deviceId}",
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.primary,
          )
        }

        OutlinedTextField(
          value = settings.warpPublicKey,
          onValueChange = {},
          readOnly = true,
          label = { Text("WARP Public Key (Base64)") },
          placeholder = { Text("Not generated yet") },
          maxLines = 2,
          trailingIcon = {
            if (settings.warpPublicKey.isNotEmpty()) {
              TextButton(onClick = {
                clipboardManager.setText(AnnotatedString(settings.warpPublicKey))
                onCopied("Public key copied")
              }) {
                Text("Copy")
              }
            }
          },
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = settings.warpPrivateKey,
          onValueChange = {},
          readOnly = true,
          label = { Text("WARP Private Key (PKCS#8 PEM)") },
          placeholder = { Text("Not generated yet") },
          maxLines = 3,
          visualTransformation = if (showPrivateKey) VisualTransformation.None else PasswordVisualTransformation(),
          trailingIcon = {
            if (settings.warpPrivateKey.isNotEmpty()) {
              Row {
                TextButton(onClick = { showPrivateKey = !showPrivateKey }) {
                  Text(if (showPrivateKey) "Hide" else "Show")
                }
                TextButton(onClick = {
                  clipboardManager.setText(AnnotatedString(settings.warpPrivateKey))
                  onCopied("Private key copied")
                }) {
                  Text("Copy")
                }
              }
            }
          },
          modifier = Modifier.fillMaxWidth(),
        )

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Button(
            onClick = onGenerateWarpKeys,
            modifier = Modifier.weight(1f),
          ) {
            Text("Generate Keys")
          }
          OutlinedButton(
            onClick = onRegisterIdentity,
            enabled = !isRegistering,
            modifier = Modifier.weight(1f),
          ) {
            if (isRegistering) {
              CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
              Spacer(Modifier.width(6.dp))
              Text("Registering...")
            } else {
              Text("Register WARP")
            }
          }
        }
      }
    }

    // Card 2: Aether Core Options (CluvexStudio/Aether)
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
          text = "Aether Core Options",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
        )

        Text("Protocol", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf("masque", "mim", "gool", "gool-classic", "wg").forEach { option ->
            FilterChip(
              selected = protocol == option,
              onClick = { protocol = option },
              label = { Text(option.uppercase()) },
            )
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("MASQUE over HTTP/2 (--h2)", style = MaterialTheme.typography.bodyMedium)
            Text(
              text = "Uses TCP 443 carrier. Turn OFF to use HTTP/3 (QUIC/UDP) over OpenVPN SOCKS5 UDP relay",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(checked = useHttp2, onCheckedChange = { useHttp2 = it })
        }

        Text("Endpoint Scan Mode (--scan)", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf("turbo", "balanced", "thorough", "stealth", "ironclad").forEach { mode ->
            FilterChip(
              selected = scanMode == mode,
              onClick = { scanMode = mode },
              label = { Text(mode) },
            )
          }
        }

        Text("Obfuscation Profile (--noize)", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf("off", "light", "balanced", "aggressive").forEach { prof ->
            FilterChip(
              selected = noizeProfile == prof,
              onClick = { noizeProfile = prof },
              label = { Text(prof) },
            )
          }
        }

        OutlinedTextField(
          value = peerEndpoint,
          onValueChange = { peerEndpoint = it },
          label = { Text("Peer Endpoint (--peer, optional)") },
          placeholder = { Text("e.g. 162.159.196.1:443") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = masqueSni,
          onValueChange = { masqueSni = it },
          label = { Text("MASQUE SNI (--masque-sni, comma-separated)") },
          placeholder = { Text("www.cloudflare.com,www.google.com") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        Text("HTTP/3 Opener (--opener)", style = MaterialTheme.typography.labelLarge)
        Text(
          text = "Packet sent ahead of HTTP/3 handshakes (requires --h2 off)",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf("auto", "stun", "quic-v2", "off").forEach { mode ->
            FilterChip(
              selected = opener == mode,
              onClick = { opener = mode },
              label = { Text(mode) },
            )
          }
        }

        OutlinedTextField(
          value = echMode,
          onValueChange = { echMode = it },
          label = { Text("ECH (--ech, optional)") },
          placeholder = { Text("auto or base64 config") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = dnsServers,
          onValueChange = { dnsServers = it },
          label = { Text("Tunnel DNS (--dns, optional)") },
          placeholder = { Text("1.1.1.1") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = apiAddress,
          onValueChange = { apiAddress = it },
          label = { Text("WARP API Address (--api-address, optional)") },
          placeholder = { Text("162.159.137.105") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = apiHost,
          onValueChange = { apiHost = it },
          label = { Text("WARP API Host (--api-host, optional)") },
          placeholder = { Text("api.devices.cloudflare.com") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("TLS ClientHello Fragmentation (--fragment)", style = MaterialTheme.typography.bodyMedium)
            Text(
              text = "Splits ClientHello on HTTP/2 carrier and WARP API calls",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(checked = fragment, onCheckedChange = { fragment = it })
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("Skip TLS Cert Verification (--insecure)", style = MaterialTheme.typography.bodyMedium)
            Text(
              text = "Skip certificate checks for Zero Trust login and Tor bridge downloads",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(checked = insecure, onCheckedChange = { insecure = it })
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text("Quick Reconnect (--quick-reconnect)", style = MaterialTheme.typography.bodyMedium)
            Text(
              text = "Reuses the last working WARP endpoint without rescanning",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(checked = quickReconnect, onCheckedChange = { quickReconnect = it })
        }
      }
    }

    // Card 2b: Gool & Outbound Country Settings (Aether v2.5+)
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
          text = "Gool & Outbound Country (Aether v2.5+)",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
        )
        Text(
          text = "Gool (--gool) routes WireGuard inside MASQUE via public NAT64 in NL, GB, FI, or US. Handshake-Via performs the HTTP/3 handshake abroad before moving traffic direct.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        val nat64Normalized = nat64.trim()
        val nat64Countries = listOf("NL", "GB", "FI", "US")
        val selectedNat64Countries = nat64Normalized
          .split(',', ' ', '\t', '\n', '\r', ';')
          .map { it.trim().uppercase() }
          .filter { it in nat64Countries }
          .toSet()
        val isNat64Auto = nat64Normalized.isEmpty() || nat64Normalized.equals("auto", ignoreCase = true)
        val isNat64Off = nat64Normalized.equals("off", ignoreCase = true)

        Text("Gool NAT64 Outbound Country (--nat64)", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          FilterChip(
            selected = isNat64Auto,
            onClick = { nat64 = "auto" },
            label = { Text("Auto") },
          )
          nat64Countries.forEach { country ->
            val isSelected = selectedNat64Countries.contains(country)
            FilterChip(
              selected = isSelected,
              onClick = {
                val next = if (isSelected) selectedNat64Countries - country else selectedNat64Countries + country
                nat64 = if (next.isEmpty()) {
                  "auto"
                } else {
                  nat64Countries.filter { next.contains(it) }.joinToString(",")
                }
              },
              label = { Text(country) },
            )
          }
          FilterChip(
            selected = isNat64Off,
            onClick = { nat64 = "off" },
            label = { Text("Off") },
          )
        }

        OutlinedTextField(
          value = nat64,
          onValueChange = { nat64 = it },
          label = { Text("NAT64 Countries or /96 Prefix (--nat64)") },
          placeholder = { Text("auto, off, GB, NL,FI,US or IPv6 /96") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = goolPeer,
          onValueChange = { goolPeer = it },
          label = { Text("Gool Inner WireGuard Peer (--gool-peer, optional)") },
          placeholder = { Text("e.g. 162.159.192.1:2408") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = exitLoc,
          onValueChange = { exitLoc = it },
          label = { Text("Exit Country Policy (--exit-loc, optional)") },
          placeholder = { Text("e.g. !IR,AZ,RU or GB,NL") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
          value = handshakeVia,
          onValueChange = { handshakeVia = it },
          label = { Text("HTTP/3 Handshake Via (--handshake-via, optional)") },
          placeholder = { Text("e.g. DE or socks5://127.0.0.1:1080") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf("" to "Off", "DE" to "DE", "NL" to "NL", "GB" to "GB", "US" to "US").forEach { (code, label) ->
            AssistChip(
              onClick = { handshakeVia = code },
              label = { Text(label) },
            )
          }
        }
        Text(
          text = "Note: --handshake-via uses HTTP/3 only (disable --h2 above when enabled).",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    // Card 3: Built-in Psiphon Settings (added in Aether v2.3.0+)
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
          text = "Psiphon Settings (Aether v2.3+)",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold,
        )
        Text(
          text = "Chain built-in Psiphon inside the WARP tunnel (--psiphon), reach WARP through Psiphon (--psiphon-reverse), or run plain Psiphon (--psiphon-only).",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text("Psiphon Mode", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          val modeOptions = listOf(
            "off" to "Off",
            "chain" to "Inside WARP (--psiphon)",
            "reverse" to "WARP in Psiphon (--psiphon-reverse)",
            "only" to "Psiphon Only (--psiphon-only)",
          )
          modeOptions.forEach { (key, label) ->
            FilterChip(
              selected = psiphonMode == key,
              onClick = { psiphonMode = key },
              label = { Text(label) },
            )
          }
        }

        if (psiphonMode != "off") {
          Text("Transport Shape (--psiphon-mode)", style = MaterialTheme.typography.labelLarge)
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("auto", "cdn", "direct").forEach { shape ->
              FilterChip(
                selected = psiphonShape == shape,
                onClick = { psiphonShape = shape },
                label = { Text(shape) },
              )
            }
          }
          if (psiphonShape == "cdn") {
            Text(
              text = "Note: 'auto' is recommended when chaining behind OpenVPN/WARP. 'cdn' scans fronted CDN edges (HTTP 400 warnings occur on mismatched edges); select specific CDN Edge Sets or custom edge IPs/SNI below to narrow the scan.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }

          val selectedSets = psiphonCdnSets
            .split(',', ' ', '\t', '\n', '\r', ';')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
          val availableCdnSets = listOf(
            "cloudflare",
            "fastly",
            "cloudfront",
            "psiphon-akamai",
            "psiphon-bunny",
            "vercel",
            "github",
            "curated-fronting",
            "legacy-android-overrides",
          )
          Text("CDN Edge Sets (--psiphon-cdn-sets, optional)", style = MaterialTheme.typography.labelLarge)
          Text(
            text = "Leave all unselected to scan all built-in CDN edge lists.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            availableCdnSets.forEach { setName ->
              val isSelected = selectedSets.contains(setName)
              FilterChip(
                selected = isSelected,
                onClick = {
                  val next = if (isSelected) selectedSets - setName else selectedSets + setName
                  psiphonCdnSets = availableCdnSets.filter { next.contains(it) }.joinToString(",")
                },
                label = { Text(setName) },
              )
            }
          }

          OutlinedTextField(
            value = psiphonRegion,
            onValueChange = { input ->
              if (input.length <= 4) {
                psiphonRegion = input.uppercase()
              }
            },
            label = { Text("Exit Region (--psiphon-region, optional)") },
            placeholder = { Text("e.g. DE, US, NL (blank = auto)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("" to "Auto", "DE" to "DE", "NL" to "NL", "US" to "US", "GB" to "GB").forEach { (code, label) ->
              AssistChip(
                onClick = { psiphonRegion = code },
                label = { Text(label) },
              )
            }
          }

          OutlinedTextField(
            value = psiphonHttpBind,
            onValueChange = { psiphonHttpBind = it },
            label = { Text("HTTP CONNECT Proxy (--psiphon-http, optional)") },
            placeholder = { Text("e.g. 127.0.0.1:8118") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )

          OutlinedTextField(
            value = psiphonCdnIps,
            onValueChange = { psiphonCdnIps = it },
            label = { Text("CDN Edge IPs (--psiphon-cdn-ips, optional)") },
            placeholder = { Text("Comma-separated CDN edge IPs") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )

          OutlinedTextField(
            value = psiphonCdnSni,
            onValueChange = { psiphonCdnSni = it },
            label = { Text("CDN SNI (--psiphon-cdn-sni, optional)") },
            placeholder = { Text("Comma-separated SNI hostnames") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
          )

          OutlinedTextField(
            value = psiphonConfigJson,
            onValueChange = { psiphonConfigJson = it },
            label = { Text("Custom Psiphon JSON Config (--psiphon-config, optional)") },
            placeholder = { Text("Optional JSON overrides layered on built-in config") },
            minLines = 3,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth(),
          )
        }
      }
    }

    if (isEngineRunning) {
      Text(
        text = "Engine is running. Changes apply on next start.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
      )
    }

    Button(
      onClick = {
        onSaveSettings(
          settings.copy(
            protocol = protocol,
            useHttp2 = useHttp2,
            scanMode = scanMode,
            noizeProfile = noizeProfile,
            peerEndpoint = peerEndpoint.trim(),
            masqueSni = masqueSni.trim().ifEmpty { "www.cloudflare.com" },
            fragment = fragment,
            echMode = echMode.trim(),
            dnsServers = dnsServers.trim(),
            apiAddress = apiAddress.trim(),
            apiHost = apiHost.trim(),
            quickReconnect = quickReconnect,
            psiphonMode = psiphonMode,
            psiphonShape = psiphonShape,
            psiphonRegion = psiphonRegion.trim().uppercase(),
            psiphonHttpBind = psiphonHttpBind.trim(),
            psiphonConfigJson = psiphonConfigJson.trim(),
            psiphonCdnIps = psiphonCdnIps.trim(),
            psiphonCdnSni = psiphonCdnSni.trim(),
            psiphonCdnSets = psiphonCdnSets.trim(),
            nat64 = nat64.trim().ifEmpty { "auto" },
            goolPeer = goolPeer.trim(),
            exitLoc = exitLoc.trim(),
            handshakeVia = handshakeVia.trim(),
            opener = opener,
            insecure = insecure,
          )
        )
      },
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text("Save Aether Settings")
    }
  }
}
