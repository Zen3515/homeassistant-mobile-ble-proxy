package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/**
 * Many phones fail to connect while scanning (status 133, or 147 after 5 s). The scan stops
 * before connecting and starts again once no connection is being set up.
 */
internal class ConnectScanPause(
    private val pauseScanning: (() -> BluetoothScanPauseToken)?,
    private val resumeScanning: (BluetoothScanPauseToken) -> Boolean,
) {
    private var pausedScan: BluetoothScanPauseToken? = null

    /** Returns true when a running scan was stopped, so connecting should wait. */
    fun pauseBeforeConnect(): Boolean {
        val pauseToken = pauseScanning?.invoke() ?: return false
        if (!pauseToken.wasRunning) return false
        pausedScan = pauseToken
        return true
    }

    fun resumeIfNoneConnecting(anyConnecting: Boolean) {
        val pauseToken = pausedScan ?: return
        if (anyConnecting) return
        pausedScan = null
        resumeScanning(pauseToken)
    }
}
