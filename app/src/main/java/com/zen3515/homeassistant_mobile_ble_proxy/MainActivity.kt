package com.zen3515.homeassistant_mobile_ble_proxy

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.automirrored.outlined.Subject
import androidx.compose.material.icons.outlined.Settings as SettingsIcon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.MainUiState
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.MainViewModel
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxyLaunchContract
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxyRuntimeState
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxySettings
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxySettingsJsonCodec
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.RuntimePermissionPolicy
import com.zen3515.homeassistant_mobile_ble_proxy.ui.AndroidSetupScreen
import com.zen3515.homeassistant_mobile_ble_proxy.ui.CrashReportViewer
import com.zen3515.homeassistant_mobile_ble_proxy.ui.LogsScreen
import com.zen3515.homeassistant_mobile_ble_proxy.ui.OverviewScreen
import com.zen3515.homeassistant_mobile_ble_proxy.ui.ProxyEditorState
import com.zen3515.homeassistant_mobile_ble_proxy.ui.AdvertisementFiltersScreen
import com.zen3515.homeassistant_mobile_ble_proxy.ui.ManagedTargetDevicesScreen
import com.zen3515.homeassistant_mobile_ble_proxy.ui.SettingsScreen
import com.zen3515.homeassistant_mobile_ble_proxy.ui.SettingsHub
import com.zen3515.homeassistant_mobile_ble_proxy.ui.theme.HaMobileBleProxyTheme
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<MainViewModel>()
    private val editor by viewModels<ProxyEditorState>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HaMobileBleProxyTheme {
                val uiState = viewModel.uiState.collectAsStateWithLifecycle()
                ProxyScreen(
                    uiState = uiState,
                    editor = editor,
                    onProxyEnabled = viewModel::setProxyEnabled,
                    onAutoStartOnBootChange = viewModel::setAutoStartOnBoot,
                    onSaveSettings = viewModel::saveSettings,
                    onClearRuntimeLogs = viewModel::clearRuntimeLogs,
                    onClearLastCrashReport = viewModel::clearLastCrashReport,
                )
            }
        }
        consumeProxyLaunchRequest(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        this.intent = intent
        consumeProxyLaunchRequest(intent)
    }

    private fun consumeProxyLaunchRequest(incomingIntent: Intent?) {
        if (!ProxyLaunchContract.shouldStartProxy(incomingIntent?.action)) {
            return
        }

        ProxyRuntimeState.appendLog("App opened from tile; starting proxy")
        viewModel.setProxyEnabled(true)
        intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
        }
    }
}

private enum class Destination(val label: String) {
    OVERVIEW("Overview"), LOGS("Logs"), SETTINGS("Settings"),
}

private enum class DetailPage { ANDROID_SETUP, CONFIGURATION, FILTERS, DEVICES }

@Composable
private fun ProxyScreen(
    uiState: State<MainUiState>,
    editor: ProxyEditorState,
    onProxyEnabled: (Boolean) -> Unit,
    onAutoStartOnBootChange: (Boolean) -> Unit,
    onSaveSettings: (ProxySettings, ProxySettings?) -> Unit,
    onClearRuntimeLogs: () -> Unit,
    onClearLastCrashReport: () -> Unit,
) {
    val context = LocalContext.current
    val settings by remember(uiState) { derivedStateOf(structuralEqualityPolicy()) { uiState.value.settings } }
    val crashReport by remember(uiState) { derivedStateOf(structuralEqualityPolicy()) { uiState.value.lastCrashReport } }
    val bleAdvEnabled = settings.bleAdvProxyEnabled
    var nextPermissions by remember { mutableStateOf(nextRuntimePermissionRequest(context, bleAdvEnabled)) }
    val permissionsGranted = nextPermissions.isEmpty()
    var batteryUnrestricted by remember { mutableStateOf(isBatteryOptimizationIgnored(context)) }
    LifecycleResumeEffect(bleAdvEnabled) {
        nextPermissions = nextRuntimePermissionRequest(context, bleAdvEnabled)
        batteryUnrestricted = isBatteryOptimizationIgnored(context)
        onPauseOrDispose { }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        nextPermissions = nextRuntimePermissionRequest(context, bleAdvEnabled)
        if (result.isEmpty()) {
            return@rememberLauncherForActivityResult
        }

        if (nextPermissions.isEmpty()) {
            Toast.makeText(context, "All requested permissions granted.", Toast.LENGTH_SHORT).show()
        } else if (false in result.values) {
            Toast.makeText(
                context,
                "Some permissions were denied. Open app permission settings if needed.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
    val exportConfigLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) {
            return@rememberLauncherForActivityResult
        }

        runCatching {
            writeTextToUri(
                context = context,
                uri = uri,
                text = ProxySettingsJsonCodec.toJson(settings),
            )
        }.onSuccess {
            Toast.makeText(context, "Config exported as JSON.", Toast.LENGTH_SHORT).show()
        }.onFailure { error ->
            Toast.makeText(
                context,
                "Failed to export config: ${error.message ?: "unknown error"}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
    val exportCrashReportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) {
            return@rememberLauncherForActivityResult
        }

        val report = crashReport
        if (report == null) {
            Toast.makeText(context, "No crash report is available.", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }

        runCatching {
            writeTextToUri(context = context, uri = uri, text = report)
        }.onSuccess {
            Toast.makeText(context, "Crash report saved.", Toast.LENGTH_SHORT).show()
        }.onFailure { error ->
            Toast.makeText(
                context,
                "Failed to save crash report: ${error.message ?: "unknown error"}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
    var pendingImportedSettings by remember {
        mutableStateOf<ProxySettings?>(null)
    }
    val importConfigLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) {
            return@rememberLauncherForActivityResult
        }

        runCatching {
            ProxySettingsJsonCodec.fromJson(readTextFromUri(context, uri))
        }.onSuccess { importedSettings ->
            pendingImportedSettings = importedSettings
        }.onFailure { error ->
            Toast.makeText(
                context,
                "Failed to import config: ${error.message ?: "invalid JSON"}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    var destination by rememberSaveable { mutableStateOf(Destination.OVERVIEW) }
    var detail by rememberSaveable { mutableStateOf<DetailPage?>(null) }
    val pages = rememberSaveableStateHolder()

    var showCrashReport by rememberSaveable { mutableStateOf(false) }
    if (showCrashReport) {
        crashReport?.let { report ->
            CrashReportViewer(
                report = report,
                onSave = { exportCrashReportLauncher.launch("ha-mobile-ble-proxy-crash.txt") },
                onClear = onClearLastCrashReport,
                onClose = { showCrashReport = false },
            )
        }
    }
    pendingImportedSettings?.let { pending ->
        AlertDialog(
            onDismissRequest = { pendingImportedSettings = null },
            title = { Text("Import config") },
            text = {
                Text(
                    buildImportedConfigSummary(pending),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onSaveSettings(pending, null)
                        pendingImportedSettings = null
                        Toast.makeText(context, "Config imported.", Toast.LENGTH_SHORT).show()
                    },
                ) {
                    Text("Import")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingImportedSettings = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    // A restored route only opens an editor if its in-memory draft survived recreation.
    val detailPage = detail.takeIf { it == DetailPage.ANDROID_SETUP || editor.baseline != null }
    val back = { detail = null }
    BackHandler(enabled = detailPage == DetailPage.ANDROID_SETUP, onBack = back)
    BackHandler(enabled = detailPage == null && destination != Destination.OVERVIEW) { destination = Destination.OVERVIEW }

    if (detailPage != null && detailPage != DetailPage.ANDROID_SETUP) {
        pages.SaveableStateProvider(detailPage.name) {
            ConfigurationPage(
                page = detailPage,
                editor = editor,
                onNavigate = { detail = it },
                onBack = back,
                onSave = {
                    onSaveSettings(editor.editedSettings(), editor.baseline)
                    back()
                },
            )
        }
        return
    }

    AppFrame(destination, showNavigation = detailPage == null, onSelect = { destination = it }) {
        pages.SaveableStateProvider(detailPage?.name ?: destination.name) {
            if (detailPage == DetailPage.ANDROID_SETUP) {
                AndroidSetupScreen(
                    permissionsGranted = permissionsGranted,
                    requestBackgroundLocation = Build.VERSION.SDK_INT == Build.VERSION_CODES.R &&
                        Manifest.permission.ACCESS_BACKGROUND_LOCATION in nextPermissions,
                    batteryUnrestricted = batteryUnrestricted,
                    onRequestPermissions = {
                        nextPermissions = nextRuntimePermissionRequest(context, bleAdvEnabled)
                        if (nextPermissions.isNotEmpty()) permissionLauncher.launch(nextPermissions.toTypedArray())
                    },
                    onRequestBattery = { requestBatteryExemption(context) },
                    onPermissionSettings = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
                        }
                    },
                    onBatterySettings = { openBatterySettings(context) },
                    onBack = back,
                )
            } else when (destination) {
                Destination.OVERVIEW -> {
                    // Log arrivals should not redraw the dashboard or its scanner metrics.
                    val runtime by remember(uiState) {
                        derivedStateOf(structuralEqualityPolicy()) { uiState.value.runtime.copy(logLines = emptyList()) }
                    }
                    OverviewScreen(
                        runtime, settings, permissionsGranted, batteryUnrestricted, crashReport != null,
                        onProxyEnabled, onOpenSetup = { detail = DetailPage.ANDROID_SETUP },
                        onOpenLogs = { destination = Destination.LOGS },
                        onViewCrashReport = { showCrashReport = true },
                    )
                }
                Destination.LOGS -> {
                    val lines by remember(uiState) {
                        derivedStateOf(structuralEqualityPolicy()) { uiState.value.runtime.logLines }
                    }
                    LogsScreen(
                        logLines = lines,
                        hasCrashReport = crashReport != null,
                        onViewCrashReport = { showCrashReport = true },
                        onClearLogs = onClearRuntimeLogs,
                    )
                }
                Destination.SETTINGS -> SettingsHub(
                    settings = settings,
                    appVersion = remember(context) { readAppVersionName(context) },
                    onConfigure = {
                        editor.open(settings)
                        listOf(DetailPage.CONFIGURATION, DetailPage.FILTERS, DetailPage.DEVICES).forEach { pages.removeState(it.name) }
                        detail = DetailPage.CONFIGURATION
                    },
                    onOpenSetup = { detail = DetailPage.ANDROID_SETUP },
                    onBootChange = onAutoStartOnBootChange,
                    onExport = { exportConfigLauncher.launch("ha-mobile-ble-proxy-config.json") },
                    onImport = { importConfigLauncher.launch(arrayOf("application/json", "text/*")) },
                    onUpdates = { openObtainiumImport(context) },
                )
            }
        }
    }
}

@Composable
private fun AppFrame(
    destination: Destination,
    showNavigation: Boolean,
    onSelect: (Destination) -> Unit,
    content: @Composable () -> Unit,
) {
    Scaffold(bottomBar = { if (showNavigation) ProxyNavigation(destination, onSelect) }) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(Modifier.widthIn(max = 680.dp).fillMaxSize()) { content() }
        }
    }
}

@Composable
private fun ProxyNavigation(destination: Destination, onSelect: (Destination) -> Unit) {
    Column {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
            Destination.entries.forEach { item ->
                val icon = when (item) {
                    Destination.OVERVIEW -> Icons.Outlined.Dashboard
                    Destination.LOGS -> Icons.AutoMirrored.Outlined.Subject
                    Destination.SETTINGS -> Icons.Outlined.SettingsIcon
                }
                NavigationBarItem(
                    selected = destination == item,
                    onClick = { onSelect(item) },
                    icon = { Icon(icon, contentDescription = null) },
                    label = { Text(item.label) },
                    colors = NavigationBarItemDefaults.colors(
                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedTextColor = MaterialTheme.colorScheme.primary,
                    ),
                )
            }
        }
    }
}

@Composable
private fun ConfigurationPage(
    page: DetailPage,
    editor: ProxyEditorState,
    onNavigate: (DetailPage) -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    when (page) {
        DetailPage.CONFIGURATION -> SettingsScreen(
            baselineSettings = editor.baseline ?: return,
            draftSettings = editor.draft,
            apiPortInput = editor.port,
            flushIntervalInput = editor.flush,
            dedupWindowInput = editor.dedup,
            discoveryThrottleIntervalInput = editor.discovery,
            watchdogIntervalInput = editor.watchdog,
            lowRateChecksInput = editor.lowRate,
            onDraftSettingsChange = { editor.draft = it },
            onApiPortInputChange = { editor.port = it.filter(Char::isDigit).take(5) },
            onFlushIntervalInputChange = { editor.flush = it.filter(Char::isDigit).take(5) },
            onDedupWindowInputChange = { editor.dedup = it.filter(Char::isDigit).take(5) },
            onDiscoveryThrottleIntervalInputChange = { editor.discovery = it.filter(Char::isDigit).take(8) },
            onWatchdogIntervalInputChange = { editor.watchdog = it.filter(Char::isDigit).take(6) },
            onLowRateChecksInputChange = { editor.lowRate = it.filter(Char::isDigit).take(2) },
            onOpenFilters = { onNavigate(DetailPage.FILTERS) },
            onOpenManagedTargetDevices = { onNavigate(DetailPage.DEVICES) },
            onBack = onBack,
            onSave = onSave,
        )
        DetailPage.FILTERS -> AdvertisementFiltersScreen(
            rules = editor.draft.advertisementFilters,
            onRulesChange = { editor.draft = editor.draft.copy(advertisementFilters = it) },
            onBack = { onNavigate(DetailPage.CONFIGURATION) },
        )
        DetailPage.DEVICES -> ManagedTargetDevicesScreen(
            autoAddMatchedDevices = editor.draft.autoAddMatchedDevicesToLockScreenTargets,
            advertisementFilters = editor.draft.advertisementFilters,
            targets = editor.draft.managedTargetDevices,
            onAutoAddMatchedDevicesChange = { editor.draft = editor.draft.copy(autoAddMatchedDevicesToLockScreenTargets = it) },
            onTargetsChange = { editor.draft = editor.draft.copy(managedTargetDevices = it) },
            onBack = { onNavigate(DetailPage.CONFIGURATION) },
        )
        DetailPage.ANDROID_SETUP -> Unit
    }
}

private fun nextRuntimePermissionRequest(
    context: Context,
    bleAdvProxyEnabled: Boolean,
): List<String> {
    val required = RuntimePermissionPolicy.requiredPermissions(Build.VERSION.SDK_INT, bleAdvProxyEnabled)
    return RuntimePermissionPolicy.permissionsToRequest(context, required)
}

private fun isBatteryOptimizationIgnored(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val powerManager = context.getSystemService(PowerManager::class.java) ?: return false
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
}

// Triggered by the setup button. Doze can interrupt the proxy's continuous BLE-to-LAN connection.
@SuppressLint("BatteryLife")
private fun requestBatteryExemption(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
    runCatching { context.startActivity(request) }.onFailure {
        openBatterySettings(context)
    }
}

private fun openBatterySettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}

private fun openObtainiumImport(context: Context) {
    val url = context.getString(R.string.obtainium_app_url)
    val intent = Intent(Intent.ACTION_VIEW, url.toUri())
    runCatching {
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "Could not open the Obtainium import link.", Toast.LENGTH_LONG).show()
    }
}

private fun writeTextToUri(context: Context, uri: Uri, text: String) {
    val outputStream = context.contentResolver.openOutputStream(uri)
        ?: throw IOException("Could not open the selected file for writing.")
    outputStream.bufferedWriter().use { writer ->
        writer.write(text)
    }
}

private fun readTextFromUri(context: Context, uri: Uri): String {
    val inputStream = context.contentResolver.openInputStream(uri)
        ?: throw IOException("Could not open the selected file for reading.")
    return inputStream.bufferedReader().use { reader ->
        reader.readText()
    }
}

private fun buildImportedConfigSummary(settings: ProxySettings): String {
    return buildString {
        append("Replace the current proxy settings with the imported JSON backup?\n\n")
        append("Node: ${settings.nodeName}\n")
        append("Friendly name: ${settings.friendlyName}\n")
        append("Filters: ${settings.advertisementFilters.size}\n")
        append("Managed target devices: ${settings.managedTargetDevices.size}\n")
        append("Auto start on boot: ${if (settings.autoStartOnBoot) "on" else "off"}")
    }
}

private fun readAppVersionName(context: Context): String {
    val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(0),
        )
    } else {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0)
    }
    return packageInfo.versionName?.ifBlank { "unknown" } ?: "unknown"
}
