package com.zen3515.homeassistant_mobile_ble_proxy.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.core.content.getSystemService
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxySettings

@Composable
internal fun ConnectionDetails(settings: ProxySettings, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connection details") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("In Home Assistant, open Settings → Devices & services and select the discovered ESPHome device.")
                HorizontalDivider()
                Text(settings.friendlyName, style = MaterialTheme.typography.titleMedium)
                Text("Node · ${settings.nodeName}\nSaved API port · ${settings.apiPort}")
                Text(
                    if (settings.espHomeApiEncryptionKey.isNotBlank()) "When prompted, paste the encryption key into Home Assistant."
                    else "Encryption is disabled in the saved configuration.",
                )
                Text("Restart the proxy after changing the port or key.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            if (settings.espHomeApiEncryptionKey.isNotBlank()) {
                TextButton(onClick = { copyEncryptionKey(context, settings.espHomeApiEncryptionKey) }) {
                    Text("Copy encryption key")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

internal fun copyEncryptionKey(context: Context, key: String) {
    val clipboard = context.getSystemService<ClipboardManager>() ?: return
    val clip = ClipData.newPlainText("ESPHome encryption key", key)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    // The SDK's nullable getter and non-null setter expose primaryClip as a Kotlin val.
    @Suppress("UsePropertyAccessSyntax")
    clipboard.setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, "Encryption key copied", Toast.LENGTH_SHORT).show()
    }
}
