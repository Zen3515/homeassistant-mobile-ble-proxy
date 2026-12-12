package com.zen3515.homeassistant_mobile_ble_proxy.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

private enum class LogFilter(val label: String) {
    ALL("All events"),
    ERRORS("Errors"),
    PACKETS("GATT packets"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LogsScreen(
    logLines: List<String>,
    hasCrashReport: Boolean,
    onViewCrashReport: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL) }
    var wrap by rememberSaveable { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmClearLogs by rememberSaveable { mutableStateOf(false) }
    // The runtime replaces its list on append. Keeping the current reference freezes only the view.
    var pausedLines by remember { mutableStateOf<List<String>?>(null) }
    val source = pausedLines ?: logLines
    val matches = filteredLogRows(source, filter)
    val rows = matches.orEmpty()

    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                ScreenHeading("Logs")
                val count = when {
                    matches == null -> "Filtering events…"
                    rows.size == 1 -> "1 event"
                    else -> "${rows.size} events"
                }
                Text(
                    text = if (pausedLines == null) "$count · Newest first" else "$count · Display paused",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = { pausedLines = if (pausedLines == null) logLines else null },
                enabled = source.isNotEmpty(),
            ) {
                Icon(
                    imageVector = if (pausedLines == null) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    contentDescription = if (pausedLines == null) "Pause log display" else "Resume log display",
                )
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = "Log options")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Wrap lines") },
                        trailingIcon = { if (wrap) Icon(Icons.Outlined.Check, contentDescription = "Enabled") },
                        onClick = {
                            wrap = !wrap
                            menuOpen = false
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy all logs") },
                        enabled = logLines.isNotEmpty(),
                        onClick = {
                            menuOpen = false
                            clipboard.setText(AnnotatedString(logLines.joinToString("\n")))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Clear logs") },
                        enabled = logLines.isNotEmpty(),
                        onClick = {
                            menuOpen = false
                            confirmClearLogs = true
                        },
                    )
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // The header has already been measured. Keep room for events when the space below it is short.
            val filterScroll = if (this.maxHeight < 480.dp) {
                Modifier.horizontalScroll(rememberScrollState())
            } else Modifier
            FlowRow(
                modifier = Modifier.fillMaxWidth().then(filterScroll),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LogFilter.entries.forEach { option ->
                    FilterChip(
                        selected = filter == option,
                        onClick = { filter = option },
                        label = { Text(option.label) },
                    )
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth().weight(1f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            key(filter) {
                LazyColumn(Modifier.fillMaxSize()) {
                    if (hasCrashReport) {
                        item(contentType = "report") {
                            Surface(
                                onClick = onViewCrashReport,
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Icon(Icons.Outlined.BugReport, contentDescription = null)
                                    Column(Modifier.weight(1f)) {
                                        Text("Previous abnormal exit", style = MaterialTheme.typography.titleSmall)
                                        Text("View saved crash report", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null)
                                }
                            }
                        }
                    }
                    if (matches != null && rows.isEmpty()) {
                        item(contentType = "empty") {
                            Box(
                                modifier = Modifier.fillParentMaxWidth().fillParentMaxHeight(
                                    if (hasCrashReport) 0.65f else 1f,
                                ),
                                contentAlignment = Alignment.Center,
                            ) {
                                EmptyLogView(filter)
                            }
                        }
                    } else {
                        items(count = rows.size, contentType = { "event" }) { index ->
                            LogRow(rows[rows.lastIndex - index], wrap)
                            if (index < rows.lastIndex) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmClearLogs) {
        ConfirmClearDialog(
            title = "Clear all runtime logs?",
            message = "This removes all recorded events from the runtime log.",
            onConfirm = {
                confirmClearLogs = false
                pausedLines = null
                onClearLogs()
            },
            onDismiss = { confirmClearLogs = false },
        )
    }
}

@Composable
private fun EmptyLogView(filter: LogFilter) {
    Column(
        modifier = Modifier.padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
            Icon(
                Icons.Outlined.Terminal,
                contentDescription = null,
                modifier = Modifier.padding(14.dp).size(26.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Text(
            when (filter) {
                LogFilter.ALL -> "No events yet"
                LogFilter.ERRORS -> "No reported errors"
                LogFilter.PACKETS -> "No GATT packets logged"
            },
            style = MaterialTheme.typography.titleMedium,
        )
        if (filter == LogFilter.PACKETS) {
            Text(
                "Enable verbose GATT packet logs in Settings to record notifications.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun LogRow(line: String, wrap: Boolean) {
    val offset = messageOffset(line)
    val isError = remember(line) { isReportedError(line) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (offset > 0) {
            Text(
                line.substring(0, offset - 1),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SelectionContainer {
            Text(
                text = line.substring(offset),
                modifier = if (wrap) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState()),
                softWrap = wrap,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

// Runtime lines are "HH:mm:ss.SSS message". Unknown formats remain readable in full.
private fun messageOffset(line: String): Int =
    if (line.length > 12 && line[2] == ':' && line[5] == ':' && line[8] == '.' && line[12] == ' ') 13 else 0

// Runtime messages have no severity field. Several GATT and transport failures use the info callback.
private val failureText = Regex(
    """\b(?:error:|error=-?[1-9]\d*\b|failed\b|unable to\b|timed out\b|denied\b|rejected\b|could not\b|returned false\b|unavailable\b|IO disconnect:)""",
    RegexOption.IGNORE_CASE,
)

private fun isReportedError(line: String): Boolean = failureText.find(line, messageOffset(line)) != null

@Composable
private fun filteredLogRows(source: List<String>, filter: LogFilter): List<String>? {
    if (filter == LogFilter.ALL || source.isEmpty()) return source
    val latest by rememberUpdatedState(source)
    return key(filter) {
        val matches by produceState<List<String>?>(null) {
            snapshotFlow { latest }.conflate().collect { snapshot ->
                value = withContext(Dispatchers.Default) {
                    snapshot.filter { line ->
                        if (filter == LogFilter.ERRORS) isReportedError(line)
                        else line.startsWith("GATT info: GATT notify data", messageOffset(line))
                    }
                }
                // While packets stream in, the next pass processes the latest buffered snapshot.
                delay(200.milliseconds)
            }
        }
        matches
    }
}

@Composable
internal fun CrashReportViewer(
    report: String,
    onSave: () -> Unit,
    onClear: () -> Unit,
    onClose: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var confirmClear by rememberSaveable(report) { mutableStateOf(false) }
    if (confirmClear) {
        ConfirmClearDialog(
            title = "Clear the crash report?",
            message = "This deletes the report stored on this device.",
            onConfirm = {
                onClear()
                onClose()
            },
            onDismiss = { confirmClear = false },
        )
        return
    }

    val preview = remember(report) { report.take(12_000) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Previous abnormal exit") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Saved on this device. Nothing is uploaded automatically.")
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(report)) }) { Text("Copy") }
                    TextButton(onClick = onSave) { Text("Save") }
                    TextButton(onClick = { confirmClear = true }) { Text("Clear") }
                }
                if (preview.length < report.length) {
                    Text("Preview shortened. Copy or save the report for the full text.")
                }
                SelectionContainer {
                    Text(preview, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

@Composable
private fun ConfirmClearDialog(
    title: String,
    message: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Clear", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
