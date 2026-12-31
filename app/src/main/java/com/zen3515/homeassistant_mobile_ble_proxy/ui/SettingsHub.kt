package com.zen3515.homeassistant_mobile_ble_proxy.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxySettings

@Composable
internal fun SettingsHub(
    settings: ProxySettings,
    appVersion: String,
    onConfigure: () -> Unit,
    onOpenSetup: () -> Unit,
    onBootChange: (Boolean) -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onUpdates: () -> Unit,
) {
    ScreenColumn {
        ScreenHeading("Settings")
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeading("Proxy")
            MenuGroup {
                ActionRow(Icons.Outlined.Tune, "Proxy configuration", "${settings.nodeName} · ${settings.apiPort}", onConfigure)
                GroupDivider()
                ActionRow(Icons.Outlined.PhoneAndroid, "Android setup", "Permissions and battery use", onOpenSetup)
                GroupDivider()
                Row(
                    Modifier.fillMaxWidth().toggleable(settings.autoStartOnBoot, role = Role.Switch, onValueChange = onBootChange)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Start on boot", style = MaterialTheme.typography.titleMedium)
                        Text("Start the proxy when Android restarts.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(settings.autoStartOnBoot, onCheckedChange = null)
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeading("Configuration backup")
            MenuGroup {
                ActionRow(Icons.Outlined.FileUpload, "Export configuration", "Save settings and API key as JSON", onExport)
                GroupDivider()
                ActionRow(Icons.Outlined.FileDownload, "Import configuration", "Restore settings from a JSON backup", onImport)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeading("App updates")
            MenuGroup {
                ActionRow(Icons.Outlined.SystemUpdate, "Open in Obtainium", "Installed version $appVersion", onUpdates)
            }
        }
    }
}

@Composable
internal fun AndroidSetupScreen(
    permissionsGranted: Boolean,
    requestBackgroundLocation: Boolean,
    batteryUnrestricted: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestBattery: () -> Unit,
    onPermissionSettings: () -> Unit,
    onBatterySettings: () -> Unit,
    onBack: () -> Unit,
) {
    ScreenColumn {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
            ScreenHeading("Android setup")
        }
        SectionHeading("Permissions")
        MenuGroup {
            if (!permissionsGranted) {
                ActionRow(
                    Icons.Outlined.AdminPanelSettings,
                    if (requestBackgroundLocation) "Allow background scanning" else "Grant permissions",
                    if (requestBackgroundLocation) "Choose “Allow all the time” so the proxy can scan when it starts in the background."
                    else "Allow nearby devices, location and notifications as requested by Android.",
                    onRequestPermissions,
                )
                GroupDivider()
            }
            ActionRow(Icons.Outlined.PhonelinkSetup, "App permission settings", if (permissionsGranted) "All required permissions granted" else "Manage access in Android settings", onPermissionSettings)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            SectionHeading("Background use")
            MenuGroup {
                if (!batteryUnrestricted) {
                    ActionRow(Icons.Outlined.BatteryChargingFull, "Allow unrestricted battery", "Keep the proxy available while the screen is locked.", onRequestBattery)
                    GroupDivider()
                }
                ActionRow(Icons.Outlined.Settings, "Battery settings", if (batteryUnrestricted) "Battery use is unrestricted" else "Android is optimizing battery use", onBatterySettings)
            }
        }
    }
}
