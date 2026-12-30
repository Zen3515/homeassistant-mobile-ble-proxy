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

    /** A second request during the first one's settle interval must also wait. */
    fun pauseBeforeConnect(): Boolean {
        pausedScan?.let { return it.wasRunning }
        val pauseToken = pauseScanning?.invoke() ?: return false
        pausedScan = pauseToken
        if (!pauseToken.wasRunning) return false
        onLog("GATT connect: scan stopped for $PAUSE_BEFORE_CONNECT_MS ms before connecting")
        return true
    }

    fun resumeIfNoneConnecting(anyConnecting: Boolean) {
        val pauseToken = pausedScan ?: return
        if (anyConnecting) return
        pausedScan = null
        if (resumeScanning(pauseToken)) {
            onLog("GATT connect: scan started again")
        } else if (pauseToken.wasRunning) {
            onLog("GATT connect: scan remains stopped")
        }
    }

    companion object {
        const val PAUSE_BEFORE_CONNECT_MS = 500L
    }
}
