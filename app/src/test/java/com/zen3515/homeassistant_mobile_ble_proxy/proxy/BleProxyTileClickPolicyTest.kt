package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.os.Build.VERSION_CODES
import org.junit.Assert.assertEquals
import org.junit.Test

class BleProxyTileClickPolicyTest {
    @Test
    fun `while-in-use location needs a visible start even when the tile can launch a foreground service`() {
        for (sdk in listOf(VERSION_CODES.R, VERSION_CODES.S, VERSION_CODES.TIRAMISU, VERSION_CODES.UPSIDE_DOWN_CAKE, 36)) {
            assertEquals(
                BleProxyTileClickAction.START_WHILE_VISIBLE,
                BleProxyTileClickPolicy.actionFor(
                    isRunning = false,
                    hasScanPermissions = true,
                    sdkInt = sdk,
                    hasBackgroundLocation = false,
                ),
            )
        }
    }

    @Test
    fun `background location or an older Android allows direct start`() {
        assertEquals(
            BleProxyTileClickAction.START_DIRECTLY,
            BleProxyTileClickPolicy.actionFor(
                isRunning = false,
                hasScanPermissions = true,
                sdkInt = VERSION_CODES.R,
                hasBackgroundLocation = true,
            ),
        )
        assertEquals(
            BleProxyTileClickAction.START_DIRECTLY,
            BleProxyTileClickPolicy.actionFor(
                isRunning = false,
                hasScanPermissions = true,
                sdkInt = VERSION_CODES.Q,
                hasBackgroundLocation = false,
            ),
        )
    }

    @Test
    fun `missing permissions open the visible permission flow`() {
        assertEquals(
            BleProxyTileClickAction.START_WHILE_VISIBLE,
            BleProxyTileClickPolicy.actionFor(
                isRunning = false,
                hasScanPermissions = false,
                sdkInt = VERSION_CODES.Q,
                hasBackgroundLocation = false,
            ),
        )
    }

    @Test
    fun `stop needs no permissions or activity`() {
        assertEquals(
            BleProxyTileClickAction.STOP,
            BleProxyTileClickPolicy.actionFor(
                isRunning = true,
                hasScanPermissions = false,
                sdkInt = VERSION_CODES.S,
                hasBackgroundLocation = false,
            ),
        )
    }
}
