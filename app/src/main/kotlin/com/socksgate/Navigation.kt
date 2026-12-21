package com.socksgate

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.socksgate.data.ConnectionMode
import com.socksgate.data.EngineState
import com.socksgate.data.LogStore
import com.socksgate.ui.MainViewModel
import com.socksgate.ui.about.AboutScreen
import com.socksgate.ui.aether.AetherSettingsScreen
import com.socksgate.ui.configs.OvpnConfigsScreen
import com.socksgate.ui.logs.LogsScreen
import com.socksgate.ui.main.CredentialsDialog
import com.socksgate.ui.main.HomeScreen
import com.socksgate.ui.settings.SettingsScreen
import com.socksgate.ui.splittunnel.SplitTunnelingScreen
import com.socksgate.vpn.OpenVpnSocksService
import kotlinx.coroutines.launch

enum class AppDestination(val title: String, val iconRes: Int) {
  HOME("Home", R.drawable.ic_home),
  OVPN_CONFIGS("OpenVPN Configs", R.drawable.ic_configs),
  AETHER("Aether Settings", R.drawable.ic_vpn),
  SETTINGS("Settings", R.drawable.ic_settings),
  SPLIT_TUNNELING("Split Tunneling", R.drawable.ic_split_tunnel),
  ABOUT("About", R.drawable.ic_info),
  LOGS("Logs", R.drawable.ic_logs),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainNavigation(
  viewModel: MainViewModel = viewModel(),
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
  val snackbarHostState = remember { SnackbarHostState() }

  var currentDestination by remember { mutableStateOf(AppDestination.HOME) }

  val profiles by viewModel.profiles.collectAsStateWithLifecycle()
  val selectedProfileId by viewModel.selectedProfileId.collectAsStateWithLifecycle()
  val proxySettings by viewModel.proxySettings.collectAsStateWithLifecycle()
  val aetherSettings by viewModel.aetherSettings.collectAsStateWithLifecycle()
  val splitTunnelSettings by viewModel.splitTunnelSettings.collectAsStateWithLifecycle()
  val engineStatus by viewModel.engineStatus.collectAsStateWithLifecycle()
  val logs by viewModel.logs.collectAsStateWithLifecycle()
  val pendingPrompt by viewModel.pendingCredentialPrompt.collectAsStateWithLifecycle()
  val uiMessage by viewModel.uiMessage.collectAsStateWithLifecycle()
  val connectionCheckResult by viewModel.connectionCheckResult.collectAsStateWithLifecycle()
  val isCheckingConnection by viewModel.isCheckingConnection.collectAsStateWithLifecycle()
  val isRegisteringAether by viewModel.isRegisteringAether.collectAsStateWithLifecycle()

  LaunchedEffect(uiMessage) {
    val msg = uiMessage
    if (msg != null) {
      snackbarHostState.showSnackbar(msg)
      viewModel.consumeUiMessage()
    }
  }

  BackHandler(enabled = drawerState.isOpen || currentDestination != AppDestination.HOME) {
    if (drawerState.isOpen) {
      scope.launch { drawerState.close() }
    } else {
      currentDestination = AppDestination.HOME
    }
  }

  val startEngineServiceNow: () -> Unit = {
    val mode = aetherSettings.connectionMode
    if (mode == ConnectionMode.AETHER_ALONE) {
      viewModel.clearConnectionCheck()
      val intent = OpenVpnSocksService.createStartIntent(
        context = context,
        profileId = "aether_alone",
        profileName = "Aether Core",
        rawConfig = "",
        username = "",
        password = "",
        listenAddress = proxySettings.listenAddress,
        listenPort = proxySettings.listenPort,
        socksUsername = proxySettings.username,
        socksPassword = proxySettings.password,
        vpnMode = proxySettings.vpnMode,
        connectionMode = mode,
      )
      ContextCompat.startForegroundService(context, intent)
    } else {
      val profile = viewModel.getSelectedProfile()
      if (profile == null) {
        scope.launch { snackbarHostState.showSnackbar("Please import an OpenVPN config first") }
      } else {
        val rawConfig = viewModel.readRawConfig(profile)
        if (rawConfig == null) {
          LogStore.e("Engine", "Config file missing for '${profile.name}'")
          scope.launch { snackbarHostState.showSnackbar("Config file missing on disk") }
        } else {
          viewModel.clearConnectionCheck()
          val creds = viewModel.getCredentialsForConnection(profile.id)
          val intent = OpenVpnSocksService.createStartIntent(
            context = context,
            profileId = profile.id,
            profileName = profile.name,
            rawConfig = rawConfig,
            username = creds?.first ?: "",
            password = creds?.second ?: "",
            listenAddress = proxySettings.listenAddress,
            listenPort = proxySettings.listenPort,
            socksUsername = proxySettings.username,
            socksPassword = proxySettings.password,
            vpnMode = proxySettings.vpnMode,
            connectionMode = mode,
          )
          ContextCompat.startForegroundService(context, intent)
        }
      }
    }
  }

  val vpnConsentLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.StartActivityForResult(),
  ) { result ->
    if (result.resultCode == Activity.RESULT_OK) {
      startEngineServiceNow()
    } else {
      LogStore.w("VPN", "User denied VPN Mode permission")
      scope.launch { snackbarHostState.showSnackbar("VPN permission is required when VPN Mode is enabled") }
    }
  }

  val checkVpnConsentAndStart: () -> Unit = {
    if (proxySettings.vpnMode) {
      val prepareIntent = VpnService.prepare(context)
      if (prepareIntent != null) {
        vpnConsentLauncher.launch(prepareIntent)
      } else {
        startEngineServiceNow()
      }
    } else {
      startEngineServiceNow()
    }
  }

  val notificationPermLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission(),
  ) {
    checkVpnConsentAndStart()
  }

  val startWithNotificationCheck: () -> Unit = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
      PackageManager.PERMISSION_GRANTED
    ) {
      notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      checkVpnConsentAndStart()
    }
  }

  val triggerEngineStart: () -> Unit = {
    if (aetherSettings.connectionMode == ConnectionMode.AETHER_ALONE) {
      startWithNotificationCheck()
    } else {
      val profile = viewModel.getSelectedProfile()
      if (profile == null) {
        scope.launch { snackbarHostState.showSnackbar("Import a .ovpn config first") }
      } else if (profile.requiresAuth && viewModel.getCredentialsForConnection(profile.id) == null) {
        viewModel.openCredentialsEditor(profile, startAfterSave = true)
      } else {
        startWithNotificationCheck()
      }
    }
  }

  val openDocumentLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenDocument(),
  ) { uri ->
    if (uri != null) {
      viewModel.importConfigFromUri(uri)
    }
  }

  ModalNavigationDrawer(
    drawerState = drawerState,
    drawerContent = {
      ModalDrawerSheet {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp)) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
              painter = painterResource(R.drawable.ic_socksgate_logo),
              contentDescription = "SocksGate logo",
              modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(8.dp)),
            )
            Spacer(Modifier.width(12.dp))
            Text(
              text = "SocksGate",
              style = MaterialTheme.typography.titleLarge,
              fontWeight = FontWeight.Bold,
            )
          }
          Spacer(Modifier.height(4.dp))
          Text(
            text = "Proxy: ${proxySettings.listenAddress}:${proxySettings.listenPort}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        HorizontalDivider(modifier = Modifier.padding(bottom = 8.dp))
        listOf(
          AppDestination.HOME,
          AppDestination.OVPN_CONFIGS,
          AppDestination.AETHER,
          AppDestination.SETTINGS,
          AppDestination.SPLIT_TUNNELING,
          AppDestination.ABOUT,
        ).forEach { destination ->
          NavigationDrawerItem(
            label = { Text(destination.title) },
            icon = {
              Icon(
                painter = painterResource(destination.iconRes),
                contentDescription = destination.title,
              )
            },
            selected = currentDestination == destination,
            onClick = {
              currentDestination = destination
              scope.launch { drawerState.close() }
            },
            modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
          )
        }
        Spacer(Modifier.weight(1f))
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        NavigationDrawerItem(
          label = { Text(AppDestination.LOGS.title) },
          icon = {
            Icon(
              painter = painterResource(AppDestination.LOGS.iconRes),
              contentDescription = AppDestination.LOGS.title,
            )
          },
          selected = currentDestination == AppDestination.LOGS,
          onClick = {
            currentDestination = AppDestination.LOGS
            scope.launch { drawerState.close() }
          },
          modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
        )
        Spacer(Modifier.height(12.dp))
      }
    },
  ) {
    Scaffold(
      modifier = Modifier.fillMaxSize(),
      snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
      topBar = {
        TopAppBar(
          title = {
            Text(if (currentDestination == AppDestination.HOME) "SocksGate" else currentDestination.title)
          },
          colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            navigationIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            actionIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
          ),
          navigationIcon = {
            IconButton(onClick = { scope.launch { drawerState.open() } }) {
              Icon(
                painter = painterResource(R.drawable.ic_menu),
                contentDescription = "Open menu",
              )
            }
          },
          actions = {
            if (currentDestination != AppDestination.LOGS) {
              IconButton(onClick = { currentDestination = AppDestination.LOGS }) {
                Icon(
                  painter = painterResource(R.drawable.ic_logs),
                  contentDescription = "View logs",
                )
              }
            }
            if (currentDestination != AppDestination.SETTINGS) {
              IconButton(onClick = { currentDestination = AppDestination.SETTINGS }) {
                Icon(
                  painter = painterResource(R.drawable.ic_settings),
                  contentDescription = "Settings",
                )
              }
            }
          },
        )
      },
    ) { innerPadding ->
      val contentModifier = Modifier
        .fillMaxSize()
        .padding(innerPadding)

      when (currentDestination) {
        AppDestination.HOME -> {
          val selectedProfile = profiles.firstOrNull { it.id == selectedProfileId }
          HomeScreen(
            selectedProfile = selectedProfile,
            profileCount = profiles.size,
            proxySettings = proxySettings,
            aetherSettings = aetherSettings,
            engineStatus = engineStatus,
            connectionCheckResult = connectionCheckResult,
            isCheckingConnection = isCheckingConnection,
            onOpenConfigsClick = { currentDestination = AppDestination.OVPN_CONFIGS },
            onOpenAetherSettingsClick = { currentDestination = AppDestination.AETHER },
            onStartStopClick = {
              val isRunning = engineStatus.state == EngineState.CONNECTED ||
                engineStatus.state == EngineState.CONNECTING ||
                engineStatus.state == EngineState.DISCONNECTING
              if (isRunning) {
                viewModel.clearConnectionCheck()
                context.startService(OpenVpnSocksService.createStopIntent(context))
              } else {
                triggerEngineStart()
              }
            },
            onCheckConnectionClick = viewModel::checkConnection,
            modifier = contentModifier,
          )
        }
        AppDestination.OVPN_CONFIGS -> {
          OvpnConfigsScreen(
            profiles = profiles,
            selectedProfileId = selectedProfileId,
            engineStatus = engineStatus,
            onLoadConfigClick = { openDocumentLauncher.launch(arrayOf("*/*")) },
            onSelectProfile = viewModel::selectProfile,
            onReadRawConfig = viewModel::readRawConfig,
            onEditConfig = viewModel::editProfileConfig,
            onEditCredentials = { profile -> viewModel.openCredentialsEditor(profile) },
            onDeleteProfile = viewModel::deleteProfile,
            onMoveProfile = viewModel::moveProfile,
            modifier = contentModifier,
          )
        }
        AppDestination.AETHER -> {
          val isRunning = engineStatus.state == EngineState.CONNECTED ||
            engineStatus.state == EngineState.CONNECTING
          AetherSettingsScreen(
            settings = aetherSettings,
            isEngineRunning = isRunning,
            isRegistering = isRegisteringAether,
            onSaveSettings = { viewModel.saveAetherSettings(it, silent = true) },
            onGenerateWarpKeys = viewModel::generateWarpKeys,
            onRegisterIdentity = viewModel::registerAetherIdentity,
            onCopied = { msg ->
              scope.launch { snackbarHostState.showSnackbar(msg) }
            },
            modifier = contentModifier,
          )
        }
        AppDestination.SETTINGS -> {
          val isRunning = engineStatus.state == EngineState.CONNECTED ||
            engineStatus.state == EngineState.CONNECTING
          SettingsScreen(
            proxySettings = proxySettings,
            aetherSettings = aetherSettings,
            isEngineRunning = isRunning,
            onToggleVpnMode = viewModel::setVpnMode,
            onSelectConnectionMode = viewModel::setConnectionMode,
            onAutoSaveProxySettings = { addr, port, url, usr, pwd ->
              viewModel.saveProxySettings(addr, port, url, usr, pwd, silent = true)
            },
            modifier = contentModifier,
          )
        }
        AppDestination.SPLIT_TUNNELING -> {
          val isRunning = engineStatus.state == EngineState.CONNECTED ||
            engineStatus.state == EngineState.CONNECTING
          SplitTunnelingScreen(
            splitSettings = splitTunnelSettings,
            vpnModeEnabled = proxySettings.vpnMode,
            isEngineRunning = isRunning,
            onSelectMode = viewModel::setSplitTunnelMode,
            onTogglePackage = viewModel::toggleSplitTunnelPackage,
            onClearSelection = viewModel::clearSplitTunnelPackages,
            onOpenSettingsClick = { currentDestination = AppDestination.SETTINGS },
            modifier = contentModifier,
          )
        }
        AppDestination.ABOUT -> {
          AboutScreen(modifier = contentModifier)
        }
        AppDestination.LOGS -> {
          LogsScreen(
            logs = logs,
            onClearLogs = viewModel::clearLogs,
            onExportLogsText = viewModel::exportLogsText,
            onCopied = {
              scope.launch { snackbarHostState.showSnackbar("Logs copied to clipboard") }
            },
            modifier = contentModifier,
          )
        }
      }
    }
  }

  val prompt = pendingPrompt
  if (prompt != null) {
    CredentialsDialog(
      prompt = prompt,
      onConfirm = { user, pass, save ->
        val shouldStart = viewModel.submitCredentials(prompt.profileId, user, pass, save)
        if (shouldStart) {
          startWithNotificationCheck()
        }
      },
      onDismiss = viewModel::dismissCredentialsPrompt,
    )
  }
}
