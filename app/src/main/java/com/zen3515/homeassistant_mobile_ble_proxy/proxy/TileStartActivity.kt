package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zen3515.homeassistant_mobile_ble_proxy.ui.theme.HaMobileBleProxyTheme
import kotlinx.coroutines.flow.StateFlow

/** Provides a visible launch context when a tile tap needs while-in-use Bluetooth scanning access. */
class TileStartActivity : ComponentActivity() {
    private val request by viewModels<TileStartRequest>()
    private var resumed = false

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        request.phase = if (RuntimePermissionPolicy.missingTileStartPermissions(this).isEmpty()) TileStartPhase.READY else TileStartPhase.DENIED
        advanceWhenVisible()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HaMobileBleProxyTheme {
                val phase = request.phase
                LaunchedEffect(phase) {
                    if (phase == TileStartPhase.COMPLETE) finish()
                }
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(
                        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            modifier = Modifier.widthIn(max = 380.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            when (phase) {
                                TileStartPhase.DENIED -> {
                                    Text("Permissions needed", style = MaterialTheme.typography.titleLarge)
                                    Text(
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                                            "Allow Nearby devices and precise location to scan for Bluetooth devices."
                                        else "Allow location access to scan for Bluetooth devices.",
                                    )
                                    Button(onClick = {
                                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                                    }) { Text("Open app permissions") }
                                    TextButton(onClick = { finish() }) { Text("Close") }
                                }
                                TileStartPhase.FAILED -> TileStartFailure(
                                    runtime = ProxyRuntimeState.state,
                                    onRetry = {
                                        request.phase = TileStartPhase.READY
                                        advanceWhenVisible()
                                    },
                                    onClose = ::finish,
                                )
                                else -> {
                                    CircularProgressIndicator()
                                    Text("Starting BLE proxy…", style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        advanceWhenVisible()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (request.phase == TileStartPhase.FAILED) request.phase = TileStartPhase.READY
        advanceWhenVisible()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) advanceWhenVisible()
    }

    private fun advanceWhenVisible() {
        if (!resumed || !hasWindowFocus() || isFinishing) return
        if (request.phase != TileStartPhase.READY && request.phase != TileStartPhase.DENIED) return
        if (ProxyRuntimeState.state.value.serviceRunning) {
            finish()
            return
        }
        val missing = RuntimePermissionPolicy.missingTileStartPermissions(this)
        when {
            missing.isEmpty() -> request.start(applicationContext)
            request.askedForPermissions -> request.phase = TileStartPhase.DENIED
            else -> {
                request.askedForPermissions = true
                request.phase = TileStartPhase.REQUESTING
                permissions.launch(missing.toTypedArray())
            }
        }
    }
}

@Composable
internal fun TileStartFailure(runtime: StateFlow<ProxyRuntimeSnapshot>, onRetry: () -> Unit, onClose: () -> Unit) {
    val snapshot by runtime.collectAsStateWithLifecycle()
    Text("Couldn’t start the proxy", style = MaterialTheme.typography.titleLarge)
    snapshot.lastError?.let { Text(it) }
    Button(onClick = onRetry) { Text("Retry") }
    TextButton(onClick = onClose) { Text("Close") }
}

internal enum class TileStartPhase { READY, REQUESTING, DENIED, STARTING, COMPLETE, FAILED }

internal class TileStartRequest(private val savedState: SavedStateHandle) : ViewModel() {
    var phase by mutableStateOf(TileStartPhase.READY)
    var askedForPermissions: Boolean
        get() = savedState["asked"] ?: false
        set(value) { savedState["asked"] = value }

    fun start(context: Context) {
        phase = TileStartPhase.STARTING
        // This callback belongs to the request so the service can acknowledge it across rotations.
        ProxyServiceController.start(context, onForeground = { success ->
            phase = if (success) TileStartPhase.COMPLETE else TileStartPhase.FAILED
        })
    }
}
