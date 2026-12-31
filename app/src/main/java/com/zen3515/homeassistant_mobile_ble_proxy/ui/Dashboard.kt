package com.zen3515.homeassistant_mobile_ble_proxy.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.os.ConfigurationCompat
import com.zen3515.homeassistant_mobile_ble_proxy.R
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxyRuntimeSnapshot
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxySettings
import com.zen3515.homeassistant_mobile_ble_proxy.ui.theme.HaMobileBleProxyTheme
import com.zen3515.homeassistant_mobile_ble_proxy.ui.theme.SignalDeep
import com.zen3515.homeassistant_mobile_ble_proxy.ui.theme.SignalInk
import com.zen3515.homeassistant_mobile_ble_proxy.ui.theme.SignalViolet
import java.text.NumberFormat
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OverviewScreen(
    runtime: ProxyRuntimeSnapshot,
    settings: ProxySettings,
    permissionsGranted: Boolean,
    batteryUnrestricted: Boolean,
    hasCrashReport: Boolean,
    onProxyEnabled: (Boolean) -> Unit,
    onOpenSetup: () -> Unit,
    onOpenLogs: () -> Unit,
    onViewCrashReport: () -> Unit,
) {
    var showConnection by rememberSaveable { mutableStateOf(false) }
    if (showConnection) ConnectionDetails(settings, onDismiss = { showConnection = false })

    ScreenColumn {
        Column {
            Text("Mobile BLE Proxy", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            ScreenHeading("Overview")
        }
        StatusPanel(runtime, settings.nodeName, onProxyEnabled)
        runtime.lastError?.let { error ->
            MenuGroup { ActionRow(Icons.Outlined.ErrorOutline, "Proxy error", error, onOpenLogs) }
        }
        if (hasCrashReport) {
            MenuGroup {
                ActionRow(Icons.Outlined.ReportProblem, "Previous crash report", "Open the saved diagnostic report", onViewCrashReport)
            }
        }
        if (!permissionsGranted || !batteryUnrestricted) {
            MenuGroup {
                ActionRow(
                    Icons.Outlined.PhonelinkSetup, "Android setup",
                    if (!permissionsGranted) "Review app permissions" else "Review background battery use",
                    onOpenSetup,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeading("Traffic")
            val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.ROOT
            val format = remember(locale) { NumberFormat.getIntegerInstance(locale) }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = if (LocalDensity.current.fontScale > 1.4f) 1 else 2,
            ) {
                // Two 145 dp cards and their gap fit at 300 dp. A lone card fills its row.
                val card = Modifier.weight(1f).width(145.dp)
                Metric(Icons.Outlined.Devices, format.format(runtime.clientCount), "Connected clients", card)
                Metric(Icons.Outlined.Sensors, format.format(runtime.advertisementsForwarded), "Ads forwarded", card)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeading("Scanner")
            MenuGroup {
                var expanded by rememberSaveable { mutableStateOf(false) }
                ActionRow(
                    icon = Icons.Outlined.Radar,
                    title = runtime.scannerState.name.displayName(),
                    subtitle = runtime.activeScannerMode?.let { "${it.name.displayName()} scanning" }
                        ?: "${settings.scannerMode.name.displayName()} by default",
                    onClick = { expanded = !expanded },
                    trailing = { ExpandIcon(expanded) },
                )
                if (expanded) {
                    GroupDivider()
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Detail("App default", settings.scannerMode.name.displayName())
                        if (runtime.activeScannerMode != null && runtime.activeScannerMode != settings.scannerMode) {
                            Text("A connected ESPHome client changed the scan mode.", style = MaterialTheme.typography.bodySmall)
                        }
                        Detail("Desired profile", runtime.desiredScanProfile?.name?.displayName() ?: "None")
                        Detail("Active profile", runtime.activeScanProfile?.name?.displayName() ?: "None")
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionHeading("Home Assistant")
            MenuGroup {
                ActionRow(
                    Icons.Outlined.Link, "Connection details", "ESPHome setup and API connection",
                    onClick = { showConnection = true },
                )
            }
        }
    }
}

private fun String.displayName(): String = lowercase().replace('_', ' ').replaceFirstChar { it.titlecase() }

@Composable
private fun StatusPanel(runtime: ProxyRuntimeSnapshot, nodeName: String, onProxyEnabled: (Boolean) -> Unit) {
    val running = runtime.serviceRunning
    Box(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)
            .background(Brush.linearGradient(listOf(SignalDeep, SignalViolet))),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width - 52.dp.toPx(), size.height * 0.47f)
            for (radius in listOf(47.dp, 70.dp, 93.dp, 116.dp, 139.dp)) {
                drawCircle(Color.White.copy(alpha = 0.13f), radius.toPx(), center, style = Stroke(1.dp.toPx()))
            }
        }
        Icon(
            painterResource(R.mipmap.ic_launcher_monochrome), null,
            Modifier.align(Alignment.CenterEnd).offset(x = 22.dp).size(144.dp),
            tint = Color.White.copy(alpha = 0.92f),
        )
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("ESPHome proxy", style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.9f))
            Text(if (running) "Running" else "Stopped", style = MaterialTheme.typography.displaySmall, color = Color.White)
            Text(
                if (running && runtime.listeningPort > 0) "$nodeName · ${runtime.listeningPort}" else nodeName,
                Modifier.padding(end = 64.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = Color.White,
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { onProxyEnabled(!running) },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = SignalInk),
                contentPadding = PaddingValues(horizontal = 18.dp),
            ) {
                Icon(if (running) Icons.Outlined.Stop else Icons.Outlined.PlayArrow, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (running) "Stop proxy" else "Start proxy")
            }
        }
    }
}

@Composable
private fun Metric(icon: ImageVector, value: String, label: String, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.medium, border = panelBorder()) {
        Column(Modifier.padding(16.dp)) {
            Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(10.dp))
            Text(value, style = MaterialTheme.typography.headlineMedium)
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp), content = content,
    )
}

@Composable
internal fun ScreenHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
}

@Composable
internal fun SectionHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun MenuGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, border = panelBorder()) {
        Column(content = content)
    }
}

@Composable
private fun panelBorder() = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

@Composable
internal fun ActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit = {
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    },
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(38.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(12.dp)), Alignment.Center) {
            Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}

@Composable
internal fun GroupDivider() {
    HorizontalDivider(Modifier.padding(start = 16.dp, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun ExpandIcon(expanded: Boolean) {
    Icon(
        if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
        if (expanded) "Collapse scanner details" else "Expand scanner details",
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Detail(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Preview(name = "Overview · Light", showBackground = true)
@Preview(name = "Overview · Dark", showBackground = true, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun OverviewPreview() {
    HaMobileBleProxyTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            OverviewScreen(
                runtime = ProxyRuntimeSnapshot(), settings = ProxySettings(),
                permissionsGranted = true, batteryUnrestricted = true, hasCrashReport = false,
                onProxyEnabled = {}, onOpenSetup = {}, onOpenLogs = {}, onViewCrashReport = {},
            )
        }
    }
}
