package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectScanPauseTest {
    private var scanRunning = true
    private val resumed = mutableListOf<BluetoothScanPauseToken>()

    private val scanPause = ConnectScanPause(
        pauseScanning = {
            BluetoothScanPauseToken(wasRunning = scanRunning, profile = ScanProfile.UNLOCKED_BROAD, mode = ScannerMode.ACTIVE)
                .also { scanRunning = false }
        },
        resumeScanning = { resumed += it; true },
        onLog = {},
    )

    @Test
    fun `the scan starts again only when no connection is being set up, and only once`() {
        assertTrue(scanPause.pauseBeforeConnect())

        scanPause.resumeIfNoneConnecting(anyConnecting = true)
        assertEquals(0, resumed.size)

        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertEquals(1, resumed.size)
    }

    @Test
    fun `a scan that was not running is neither paused nor started`() {
        scanRunning = false

        assertFalse(scanPause.pauseBeforeConnect())

        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertEquals(0, resumed.size)
    }
}
