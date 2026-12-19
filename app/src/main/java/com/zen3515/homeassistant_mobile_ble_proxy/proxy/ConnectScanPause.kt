package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/**
 * Many phones fail to connect while scanning (status 133, or 147 after 5 s). The scan stops
 * before connecting and starts again once no connection is being set up.
 */
internal class ConnectScanPause(
    private val pauseScanning: (() -> BluetoothScanPauseToken)?,
    private val resumeScanning: (BluetoothScanPauseToken) -> Boolean,
    private val onLog: (String) -> Unit,
) {
    private var pausedScan: BluetoothScanPauseToken? = null

    /** Returns true when a running scan was stopped, so connecting should wait [PAUSE_BEFORE_CONNECT_MS]. */
    fun pauseBeforeConnect(): Boolean {
        val pauseToken = pauseScanning?.invoke() ?: return false
        if (!pauseToken.wasRunning) return false
        pausedScan = pauseToken
        onLog("GATT connect: scan stopped for $PAUSE_BEFORE_CONNECT_MS ms before connecting")
        return true
    }

    fun resumeIfNoneConnecting(anyConnecting: Boolean) {
        val pauseToken = pausedScan ?: return
        if (anyConnecting) return
        pausedScan = null
        if (resumeScanning(pauseToken)) {
            onLog("GATT connect: scan started again")
        } else {
            onLog("GATT connect: scan not started again because it is no longer requested")
        }
    }

    companion object {
        const val PAUSE_BEFORE_CONNECT_MS = 500L
    }
}
