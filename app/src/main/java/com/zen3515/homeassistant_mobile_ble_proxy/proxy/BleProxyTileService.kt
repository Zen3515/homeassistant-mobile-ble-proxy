package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.zen3515.homeassistant_mobile_ble_proxy.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@RequiresApi(Build.VERSION_CODES.N)
class BleProxyTileService : TileService() {
    private var listeningJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listeningJob?.cancel()
        listeningJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            ProxyRuntimeState.state.map { it.serviceRunning }.distinctUntilChanged().collect(::updateTileState)
        }
    }

    override fun onStopListening() {
        listeningJob?.cancel()
        super.onStopListening()
    }

    override fun onDestroy() {
        listeningJob?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val action = BleProxyTileClickPolicy.actionFor(
            isRunning = ProxyRuntimeState.state.value.serviceRunning,
            hasScanPermissions = RuntimePermissionPolicy.missingTileStartPermissions(this).isEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            hasBackgroundLocation = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        )
        when (action) {
            BleProxyTileClickAction.STOP -> ProxyServiceController.stop(this)
            BleProxyTileClickAction.START_WHILE_VISIBLE -> openStartActivity()
            BleProxyTileClickAction.START_DIRECTLY -> {
                ProxyServiceController.start(this) { promoted ->
                    if (!promoted) openStartActivity()
                }
            }
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openStartActivity() {
        val intent = Intent(this, TileStartActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTileState(running: Boolean) {
        val tile = qsTile ?: return
        val label = getString(R.string.qs_tile_label)
        val status = getString(if (running) R.string.qs_tile_status_running else R.string.qs_tile_status_stopped)
        tile.label = label
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = status
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tile.stateDescription = status
        tile.contentDescription = "$label, $status"
        tile.updateTile()
    }
}
