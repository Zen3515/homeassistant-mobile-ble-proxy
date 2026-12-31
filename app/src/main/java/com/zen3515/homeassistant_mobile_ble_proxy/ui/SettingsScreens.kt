package com.zen3515.homeassistant_mobile_ble_proxy.ui

import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.BluetoothSearching
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FilterAlt
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.AdvertisementFilterRule
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ManagedTargetDevice
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.NsdAdvertiseDefaults
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.NsdAdvertiseTransport
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.NsdInterfaceMode
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxyIdentity
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxySettings
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ScannerMode
import java.util.UUID
import kotlin.math.roundToInt

@Composable
internal fun SettingsScreen(
    baselineSettings: ProxySettings,
    draftSettings: ProxySettings,
    apiPortInput: String,
    flushIntervalInput: String,
    dedupWindowInput: String,
    discoveryThrottleIntervalInput: String,
    watchdogIntervalInput: String,
    lowRateChecksInput: String,
    onDraftSettingsChange: (ProxySettings) -> Unit,
    onApiPortInputChange: (String) -> Unit,
    onFlushIntervalInputChange: (String) -> Unit,
    onDedupWindowInputChange: (String) -> Unit,
    onDiscoveryThrottleIntervalInputChange: (String) -> Unit,
    onWatchdogIntervalInputChange: (String) -> Unit,
    onLowRateChecksInputChange: (String) -> Unit,
    onOpenFilters: () -> Unit,
    onOpenManagedTargetDevices: () -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    val context = LocalContext.current

    var showEncryptionKey by rememberSaveable { mutableStateOf(false) }
    var showSaveConfirmation by rememberSaveable { mutableStateOf(false) }
    var showDiscardConfirmation by rememberSaveable { mutableStateOf(false) }

    val nodeNameValid = draftSettings.nodeName.any { it.isLetterOrDigit() || it == '_' || it == '-' }
    val normalizedMac = ProxyIdentity.normalizeMacAddress(draftSettings.bluetoothMacOverride)
    val macValid = draftSettings.bluetoothMacOverride.isBlank() || normalizedMac != null
    val portValue = apiPortInput.toIntOrNull()
    val portValid = portValue != null && portValue in 1024..65535
    val flushIntervalValue = flushIntervalInput.toIntOrNull()
    val flushIntervalValid = flushIntervalValue != null && flushIntervalValue in 50..10_000
    val dedupWindowValue = dedupWindowInput.toIntOrNull()
    val dedupWindowValid = dedupWindowValue != null && dedupWindowValue in 0..60_000
    val discoveryThrottleIntervalValue = discoveryThrottleIntervalInput.toIntOrNull()
    val discoveryThrottleIntervalValid = discoveryThrottleIntervalValue != null &&
        discoveryThrottleIntervalValue in 0..3_600_000
    val watchdogIntervalValue = watchdogIntervalInput.toIntOrNull()
    val watchdogIntervalValid = watchdogIntervalValue != null && watchdogIntervalValue in 5_000..120_000
    val lowRateChecksValue = lowRateChecksInput.toIntOrNull()
    val lowRateChecksValid = lowRateChecksValue != null && lowRateChecksValue in 1..12
    val encryptionKeyState = parseNoiseKey(draftSettings.espHomeApiEncryptionKey)
    val filterRegexValid = draftSettings.advertisementFilters.all {
        isRegexPatternValid(it.macRegex) && isRegexPatternValid(it.nameRegex)
    }
    val managedTargetDevicesValid = draftSettings.managedTargetDevices.all(::isManagedTargetDeviceValid)

    val hasChanges = draftSettings != baselineSettings ||
        apiPortInput != baselineSettings.apiPort.toString() ||
        flushIntervalInput != baselineSettings.advertisementFlushIntervalMs.toString() ||
        dedupWindowInput != baselineSettings.advertisementDedupWindowMs.toString() ||
        discoveryThrottleIntervalInput != baselineSettings.advertisementDiscoveryThrottleIntervalMs.toString() ||
        watchdogIntervalInput != baselineSettings.scannerHealthCheckIntervalMs.toString() ||
        lowRateChecksInput != baselineSettings.scannerLowRateConsecutiveChecks.toString()
    val identityValid = nodeNameValid && macValid && portValid && encryptionKeyState != NoiseKeyState.INVALID
    val timingValid = flushIntervalValid && dedupWindowValid && discoveryThrottleIntervalValid
    val scannerValid = watchdogIntervalValid && lowRateChecksValid
    val canSave = identityValid && timingValid && scannerValid && filterRegexValid && managedTargetDevicesValid

    val requestBack = {
        if (hasChanges) {
            showDiscardConfirmation = true
        } else {
            onBack()
        }
    }

    BackHandler(onBack = requestBack)

    if (showSaveConfirmation) {
        AlertDialog(
            onDismissRequest = { showSaveConfirmation = false },
            title = { Text("Save settings") },
            text = { Text("Apply all edited settings now?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSaveConfirmation = false
                        onSave()
                    },
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveConfirmation = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showDiscardConfirmation) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirmation = false },
            title = { Text("Discard changes") },
            text = { Text("You have unsaved changes. Discard them?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardConfirmation = false
                        onBack()
                    },
                ) {
                    Text("Discard")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardConfirmation = false }) {
                    Text("Keep editing")
                }
            },
        )
    }

    EditorPage(
        title = "Proxy configuration",
        onBack = requestBack,
        action = {
            Button(onClick = { showSaveConfirmation = true }, enabled = canSave && hasChanges) {
                Text("Save")
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EditorSection(
                title = "Identity & connection",
                summary = "${draftSettings.nodeName} · Port $apiPortInput",
                icon = Icons.Outlined.Dns,
                valid = identityValid,
            ) {
                HelpText("Restart the proxy to apply changes to identity and connection details.")
                EditorField(
                    "ESPHome node name", draftSettings.nodeName,
                    { onDraftSettingsChange(draftSettings.copy(nodeName = it)) },
                    hint = "Use letters, numbers, underscores or hyphens.", valid = nodeNameValid,
                )
                EditorField(
                    "Friendly name", draftSettings.friendlyName,
                    { onDraftSettingsChange(draftSettings.copy(friendlyName = it)) },
                    hint = "The display name in Home Assistant.",
                )
                EditorField(
                    "API port", apiPortInput, onApiPortInputChange,
                    hint = "1024–65535. The ESPHome default is 6053.", valid = portValid, numeric = true,
                )
                EditorField(
                    "Bluetooth MAC address", draftSettings.bluetoothMacOverride,
                    { onDraftSettingsChange(draftSettings.copy(bluetoothMacOverride = it.trim())) },
                    hint = when {
                        !macValid -> "Use six pairs of hex digits, such as AA:BB:CC:DD:EE:FF."
                        normalizedMac != null -> "Proxy address $normalizedMac"
                        else -> "Leave blank to use the generated proxy address."
                    },
                    valid = macValid,
                )
                OutlinedTextField(
                    value = draftSettings.espHomeApiEncryptionKey,
                    onValueChange = { onDraftSettingsChange(draftSettings.copy(espHomeApiEncryptionKey = it.trim())) },
                    label = { Text("ESPHome API encryption key") },
                    singleLine = true,
                    shape = EditorFieldShape,
                    visualTransformation = if (showEncryptionKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showEncryptionKey = !showEncryptionKey }) {
                            Icon(
                                if (showEncryptionKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (showEncryptionKey) "Hide key" else "Show key",
                            )
                        }
                    },
                    supportingText = {
                        Text(when (encryptionKeyState) {
                            NoiseKeyState.EMPTY -> "An empty key disables Noise encryption."
                            NoiseKeyState.VALID -> "Use this key to pair the ESPHome integration."
                            NoiseKeyState.INVALID -> "Enter a Base64 key that decodes to 32 bytes."
                        })
                    },
                    isError = encryptionKeyState == NoiseKeyState.INVALID,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    onClick = { copyEncryptionKey(context, draftSettings.espHomeApiEncryptionKey) },
                    enabled = draftSettings.espHomeApiEncryptionKey.isNotBlank(),
                    modifier = Modifier.align(Alignment.End),
                ) { Text("Copy key") }
            }
            EditorSection(
                title = "Network discovery", summary = "mDNS · ${draftSettings.nsdInterfaceMode.label()}",
                icon = Icons.Outlined.Router,
            ) {
                DiscoveryOptions(
                    settings = draftSettings,
                    onChange = onDraftSettingsChange,
                )
            }
            EditorSection(
                title = "Scanner", summary = "${draftSettings.scannerMode.label()} mode · Health checks",
                icon = Icons.AutoMirrored.Outlined.BluetoothSearching,
                valid = scannerValid,
            ) {
                Column(Modifier.selectableGroup()) {
                    ScannerMode.entries.forEach { mode ->
                        RadioRow(
                            label = mode.label(), selected = mode == draftSettings.scannerMode,
                            detail = if (mode == ScannerMode.PASSIVE) "Lower-power scanning" else "Low-latency scanning",
                            onClick = { onDraftSettingsChange(draftSettings.copy(scannerMode = mode)) },
                        )
                    }
                }
                HelpText("Home Assistant can override this default. If locked scans miss updates, try Active in the phone’s ESPHome settings in Home Assistant.")
                HorizontalDivider()
                EditorField(
                    "Watchdog check interval (ms)", watchdogIntervalInput, onWatchdogIntervalInputChange,
                    hint = "Check scanner health every 5,000–120,000 ms.",
                    valid = watchdogIntervalValid, numeric = true,
                )
                EditorField(
                    "Low-rate checks before restart", lowRateChecksInput, onLowRateChecksInputChange,
                    hint = "Restart scanning after 1–12 consecutive low-throughput checks.",
                    valid = lowRateChecksValid, numeric = true,
                )
            }
            EditorSection(
                title = "Advertisement timing", summary = "Flush interval, deduplication and throttling",
                icon = Icons.Outlined.NetworkCheck, valid = timingValid,
            ) {
                EditorField(
                    "Flush interval (ms)", flushIntervalInput, onFlushIntervalInputChange,
                    hint = "Send queued advertisements every 50–10,000 ms.", valid = flushIntervalValid, numeric = true,
                )
                EditorField(
                    "Deduplication window (ms)", dedupWindowInput, onDedupWindowInputChange,
                    hint = "Ignore repeated data from each device for up to 60,000 ms. Use 0 to disable.",
                    valid = dedupWindowValid, numeric = true,
                )
                EditorField(
                    "Discovery throttle (ms)", discoveryThrottleIntervalInput, onDiscoveryThrottleIntervalInputChange,
                    hint = "0–3,600,000 ms per device. Use 0 to disable. Devices unseen for 30 minutes forward immediately.",
                    valid = discoveryThrottleIntervalValid, numeric = true,
                )
                HelpText("When either timing filter is enabled, the proxy skips advertisements from devices with an active GATT connection.")
            }
            EditorSection(
                title = "Integrations & logging", summary = "BLE advertisement proxy and GATT packet logs",
                icon = Icons.Outlined.Tune,
            ) {
                ToggleRow(
                    "BLE advertisement proxy (ble_adv)", draftSettings.bleAdvProxyEnabled,
                    { onDraftSettingsChange(draftSettings.copy(bleAdvProxyEnabled = it)) },
                    detail = "Enable raw advertisements, ESPHome services and the adapter sensor for ha-ble-adv. Also mirrors runtime logs to Android Logcat.",
                )
                HelpText("Restart the proxy after changing this option. If devices become unavailable, reload the BLE ADV integration in Home Assistant.")
                HorizontalDivider()
                ToggleRow(
                    "Verbose GATT packet logs", draftSettings.verboseGattNotifyDataLogging,
                    { onDraftSettingsChange(draftSettings.copy(verboseGattNotifyDataLogging = it)) },
                    detail = "Record the device address, handle and byte count for each incoming GATT notification.",
                )
            }

            Text(
                "Devices & filters", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 8.dp).semantics { heading() },
            )
            val enabledCount = draftSettings.advertisementFilters.count { it.enabled }
            val deviceCount = draftSettings.managedTargetDevices.size
            MenuGroup {
                ActionRow(
                    icon = Icons.Outlined.FilterAlt,
                    title = "Advertisement filters",
                    subtitle = when {
                        !filterRegexValid -> "Check the highlighted patterns."
                        enabledCount == 0 -> "Allow all advertisements"
                        enabledCount == 1 -> "1 enabled rule"
                        else -> "$enabledCount enabled rules"
                    },
                    onClick = onOpenFilters,
                )
                GroupDivider()
                ActionRow(
                    icon = Icons.Outlined.Link,
                    title = "Managed devices",
                    subtitle = when {
                        !managedTargetDevicesValid -> "Check the highlighted devices."
                        deviceCount == 0 -> "Lock-screen scanning and auto-pairing"
                        deviceCount == 1 -> "1 device"
                        else -> "$deviceCount devices"
                    },
                    onClick = onOpenManagedTargetDevices,
                )
            }
        }
    }
}

@Composable
private fun DiscoveryOptions(settings: ProxySettings, onChange: (ProxySettings) -> Unit) {
    HelpText("Choose the network where Home Assistant can discover this proxy.")
    Column(Modifier.selectableGroup()) {
        listOf(
            NsdInterfaceMode.AUTO, NsdInterfaceMode.WIFI, NsdInterfaceMode.CELLULAR,
            NsdInterfaceMode.PREFERRED, NsdInterfaceMode.DISABLED,
        ).forEach { mode ->
            RadioRow(
                label = mode.label(), selected = settings.nsdInterfaceMode == mode,
                onClick = { onChange(settings.copy(nsdInterfaceMode = mode)) },
            )
        }
    }
    if (settings.nsdInterfaceMode == NsdInterfaceMode.PREFERRED) {
        val transportOrder = NsdAdvertiseDefaults.sanitizeTransportOrder(settings.nsdTransportOrder)
        val availableTransports = transportOrder + NsdAdvertiseTransport.entries.filterNot { it in transportOrder }
        HorizontalDivider()
        HelpText("Discovery uses the first available network below. If it disconnects or announcements fail, the proxy tries the next enabled network and returns when the preferred network recovers.")
        availableTransports.forEach { transport ->
            val index = transportOrder.indexOf(transport)
            val enabled = index >= 0
            val label = transport.label()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (enabled) "${index + 1}. $label" else label,
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                )
                IconButton(
                    onClick = { onChange(settings.copy(nsdTransportOrder = transportOrder.moveTransport(index, index - 1))) },
                    enabled = index > 0,
                ) { Icon(Icons.Outlined.KeyboardArrowUp, contentDescription = "Move $label up") }
                IconButton(
                    onClick = { onChange(settings.copy(nsdTransportOrder = transportOrder.moveTransport(index, index + 1))) },
                    enabled = enabled && index < transportOrder.lastIndex,
                ) { Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = "Move $label down") }
                Switch(
                    checked = enabled,
                    enabled = !enabled || transportOrder.size > 1,
                    onCheckedChange = { checked ->
                        val nextOrder = if (checked) transportOrder + transport else transportOrder - transport
                        if (nextOrder.isNotEmpty()) {
                            onChange(settings.copy(nsdTransportOrder = NsdAdvertiseDefaults.sanitizeTransportOrder(nextOrder)))
                        }
                    },
                    modifier = Modifier.semantics { contentDescription = "Include $label" },
                )
            }
        }
    }
}

@Composable
internal fun AdvertisementFiltersScreen(
    rules: List<AdvertisementFilterRule>,
    onRulesChange: (List<AdvertisementFilterRule>) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val listState = rememberLazyListState()
    EditorPage(
        title = "Advertisement filters", onBack = onBack,
        action = {
            Button(onClick = {
                onRulesChange(rules + AdvertisementFilterRule(id = UUID.randomUUID().toString()))
                listState.requestScrollToItem(rules.size + 1)
            }) { Text("Add rule") }
        },
    ) {
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (rules.none { it.enabled }) "All advertisements allowed" else "Forward matching advertisements",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    HelpText("An advertisement passes if it meets every condition in any enabled rule. Leave a pattern blank to match any value.")
                }
            }
            itemsIndexed(rules) { index, rule ->
                EntryCard("Rule ${index + 1}", onRemove = { onRulesChange(rules.toMutableList().apply { removeAt(index) }) }) {
                    fun update(next: AdvertisementFilterRule) = onRulesChange(rules.toMutableList().apply { set(index, next) })
                    ToggleRow("Enable rule", rule.enabled, { update(rule.copy(enabled = it)) })
                    val macValid = isRegexPatternValid(rule.macRegex)
                    val nameValid = isRegexPatternValid(rule.nameRegex)
                    EditorField(
                        "MAC regex", rule.macRegex, { update(rule.copy(macRegex = it)) },
                        hint = if (macValid) "Example: ^AA:BB:CC:.*" else "Enter a valid regular expression.",
                        valid = macValid,
                    )
                    EditorField(
                        "Name regex", rule.nameRegex, { update(rule.copy(nameRegex = it)) },
                        hint = if (nameValid) "Example: Sensor|Beacon" else "Enter a valid regular expression.",
                        valid = nameValid,
                    )
                    val threshold = if (rule.minRssi <= -127) "Off" else "${rule.minRssi} dBm"
                    Text("Minimum RSSI · $threshold", style = MaterialTheme.typography.titleSmall)
                    Slider(
                        value = rule.minRssi.toFloat(),
                        onValueChange = { update(rule.copy(minRssi = it.roundToInt().coerceIn(-127, 0))) },
                        valueRange = -127f..0f,
                        modifier = Modifier.fillMaxWidth().semantics {
                            contentDescription = "Minimum RSSI"
                            stateDescription = threshold
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ManagedTargetDevicesScreen(
    autoAddMatchedDevices: Boolean,
    advertisementFilters: List<AdvertisementFilterRule>,
    targets: List<ManagedTargetDevice>,
    onAutoAddMatchedDevicesChange: (Boolean) -> Unit,
    onTargetsChange: (List<ManagedTargetDevice>) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val listState = rememberLazyListState()
    EditorPage(
        title = "Managed devices", onBack = onBack,
        action = {
            Button(onClick = {
                onTargetsChange(targets + ManagedTargetDevice(id = UUID.randomUUID().toString()))
                listState.requestScrollToItem(targets.size + 1)
            }) { Text("Add device") }
        },
    ) {
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HelpText("Android can pause unfiltered scans when the screen turns off. Use a stable MAC address when possible. For devices with a PIN or passkey, pair once on this phone.")
                    MenuGroup {
                        Column(Modifier.padding(16.dp)) {
                            ToggleRow(
                                "Auto-add matched devices", autoAddMatchedDevices, onAutoAddMatchedDevicesChange,
                                detail = if (advertisementFilters.none { it.enabled }) {
                                    "Enable an advertisement filter to start learning devices."
                                } else {
                                    "Learn exact MAC addresses from matching advertisements for lock-screen scanning."
                                },
                            )
                        }
                    }
                    if (targets.isEmpty()) {
                        Text("No managed devices", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
            itemsIndexed(targets) { index, target ->
                EntryCard("Device ${index + 1}", onRemove = { onTargetsChange(targets.toMutableList().apply { removeAt(index) }) }) {
                    fun update(next: ManagedTargetDevice) = onTargetsChange(targets.toMutableList().apply { set(index, next) })
                    val validMac = target.macAddress.isBlank() || ProxyIdentity.normalizeMacAddress(target.macAddress) != null
                    EditorField(
                        "Exact MAC address", target.macAddress,
                        { update(target.copy(macAddress = it.trim())) },
                        hint = if (validMac) "Example: AA:BB:CC:DD:EE:FF" else "Enter six pairs of hex digits.",
                        valid = validMac,
                    )
                    EditorField(
                        "Exact device name", target.name, { update(target.copy(name = it)) },
                        hint = if (target.macAddress.isNotBlank()) {
                            "Lock-screen scanning uses the MAC address even if the name is missing."
                        } else {
                            "Use the exact name the device broadcasts. A nickname in Home Assistant won’t match. Some devices omit their name."
                        },
                    )
                    if (target.macAddress.isBlank() && target.name.isBlank()) {
                        Text("Enter a MAC address or device name.", color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                    ToggleRow("Lock-screen scanning", target.enableLockScreenScan, { update(target.copy(enableLockScreenScan = it)) })
                    ToggleRow(
                        "Auto-pair device", target.enableAutoPair, { update(target.copy(enableAutoPair = it)) },
                        detail = if (target.enableAutoPair) "Enter the exact MAC address for pairing. Restart the proxy after saving." else null,
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorPage(
    title: String, onBack: () -> Unit, action: @Composable () -> Unit, content: @Composable () -> Unit,
) {
    Scaffold { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text(
                    title, style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                action()
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(Modifier.widthIn(max = 680.dp).fillMaxWidth().weight(1f)) { content() }
        }
    }
}

@Composable
private fun EditorSection(
    title: String,
    summary: String,
    icon: ImageVector,
    valid: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    MenuGroup {
        ActionRow(
            icon = icon,
            title = title,
            subtitle = if (valid) summary else "Check the highlighted fields.",
            onClick = { expanded = !expanded },
            trailing = {
                Icon(
                    if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse $title" else "Expand $title",
                    tint = if (valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            },
        )
        if (expanded) {
            GroupDivider()
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun EntryCard(title: String, onRemove: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    MenuGroup {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onRemove) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            }
            content()
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, detail: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = checked, role = Role.Switch, onValueChange = onChange,
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            detail?.let { HelpText(it) }
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit, detail: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
            selected = selected, role = Role.RadioButton, onClick = onClick,
        ),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            detail?.let { HelpText(it) }
        }
    }
}

private val EditorFieldShape = RoundedCornerShape(12.dp)

@Composable
private fun EditorField(
    label: String, value: String, onChange: (String) -> Unit, hint: String? = null,
    valid: Boolean = true, numeric: Boolean = false,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) },
        supportingText = hint?.let { { Text(it) } },
        shape = EditorFieldShape, singleLine = true,
        keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        isError = !valid, modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun HelpText(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

private fun ScannerMode.label() = when (this) {
    ScannerMode.PASSIVE -> "Passive"
    ScannerMode.ACTIVE -> "Active"
}

private fun NsdInterfaceMode.label() = when (this) {
    NsdInterfaceMode.AUTO -> "Automatic"
    NsdInterfaceMode.WIFI -> "Wi-Fi only"
    NsdInterfaceMode.CELLULAR -> "Cellular only"
    NsdInterfaceMode.PREFERRED -> "Preferred network order"
    NsdInterfaceMode.DISABLED -> "Disabled"
    NsdInterfaceMode.VPN -> "Legacy VPN"
}

private fun NsdAdvertiseTransport.label() = when (this) {
    NsdAdvertiseTransport.VPN -> "VPN"
    NsdAdvertiseTransport.WIFI -> "Wi-Fi"
    NsdAdvertiseTransport.CELLULAR -> "Cellular"
}

private enum class NoiseKeyState {
    EMPTY,
    VALID,
    INVALID,
}

private fun isManagedTargetDeviceValid(target: ManagedTargetDevice): Boolean {
    val hasValidMac = target.macAddress.isBlank() || ProxyIdentity.normalizeMacAddress(target.macAddress) != null
    val hasAnySelector = target.macAddress.isNotBlank() || target.name.trim().isNotBlank()
    return hasValidMac && hasAnySelector
}

private fun isRegexPatternValid(pattern: String): Boolean =
    pattern.isBlank() || runCatching { Regex(pattern) }.isSuccess

private fun parseNoiseKey(value: String): NoiseKeyState {
    if (value.isBlank()) {
        return NoiseKeyState.EMPTY
    }

    val normalized = value.filterNot(Char::isWhitespace)
    val decoded = runCatching { Base64.decode(normalized, Base64.DEFAULT) }.getOrNull() ?: return NoiseKeyState.INVALID

    return if (decoded.size == 32) NoiseKeyState.VALID else NoiseKeyState.INVALID
}

private fun List<NsdAdvertiseTransport>.moveTransport(
    fromIndex: Int,
    toIndex: Int,
): List<NsdAdvertiseTransport> {
    if (fromIndex !in indices || toIndex !in indices || fromIndex == toIndex) {
        return this
    }
    return toMutableList().apply {
        val item = removeAt(fromIndex)
        add(toIndex, item)
    }
}
