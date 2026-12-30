package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/** Each radio user owns a distinct pause, even when the scanner was already idle. */
internal class BluetoothScanPauseToken(val wasRunning: Boolean)

/** Accessed under the scan engine's monitor. Scan requests can change during a pause. */
internal class BluetoothScanPauses {
    private val active = mutableSetOf<BluetoothScanPauseToken>()
    var requested = false
    val canStart: Boolean get() = requested && active.isEmpty()

    fun acquire(running: Boolean): BluetoothScanPauseToken {
        // A GATT request arriving just after an advertising burst paused the scan must
        // still allow the controller time to stop scanning.
        val token = BluetoothScanPauseToken(running || active.any { it.wasRunning })
        active.add(token)
        return token
    }

    fun release(token: BluetoothScanPauseToken): Boolean = active.remove(token) && canStart
}
