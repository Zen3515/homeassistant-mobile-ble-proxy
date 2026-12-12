package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.os.Build

internal enum class BleProxyTileClickAction { START_DIRECTLY, START_WHILE_VISIBLE, STOP }

internal object BleProxyTileClickPolicy {
    fun actionFor(
        isRunning: Boolean,
        hasScanPermissions: Boolean,
        sdkInt: Int,
        hasBackgroundLocation: Boolean,
    ): BleProxyTileClickAction = when {
        isRunning -> BleProxyTileClickAction.STOP
        !hasScanPermissions -> BleProxyTileClickAction.START_WHILE_VISIBLE
        // Starting a location FGS from the background on Android 11+ can leave BLE scans
        // without location access even when the foreground service starts successfully.
        sdkInt >= Build.VERSION_CODES.R && !hasBackgroundLocation -> BleProxyTileClickAction.START_WHILE_VISIBLE
        else -> BleProxyTileClickAction.START_DIRECTLY
    }
}
