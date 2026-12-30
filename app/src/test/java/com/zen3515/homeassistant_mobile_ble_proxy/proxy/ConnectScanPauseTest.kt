package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectScanPauseTest {
    private val pauses = BluetoothScanPauses().apply { requested = true }
    private var scanRunning = true
    private val resumed = mutableListOf<BluetoothScanPauseToken>()

    private val scanPause = ConnectScanPause(
        pauseScanning = {
            pauses.acquire(scanRunning).also { scanRunning = false }
        },
        resumeScanning = { token ->
            pauses.release(token).also { start ->
                if (start) {
                    scanRunning = true
                    resumed += token
                }
            }
        },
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
    fun overlappingRequestsWaitForTheScanAndResumeOnlyOnce() {
        assertTrue(scanPause.pauseBeforeConnect())
        assertTrue(scanPause.pauseBeforeConnect())
        scanPause.resumeIfNoneConnecting(anyConnecting = true)
        assertTrue(resumed.isEmpty())
        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertEquals(1, resumed.size)
        assertTrue(resumed.single().wasRunning)
    }

    @Test
    fun `a scan that was not running is neither paused nor started`() {
        scanRunning = false
        pauses.requested = false

        assertFalse(scanPause.pauseBeforeConnect())

        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertEquals(0, resumed.size)
        pauses.requested = true
        assertTrue(pauses.canStart)
    }

    @Test
    fun advertisingFinishingDuringConnectCannotResumeScanning() {
        val advertising = pauses.acquire(running = true)
        scanRunning = false
        assertTrue(scanPause.pauseBeforeConnect())
        assertFalse(pauses.release(advertising))
        assertFalse(pauses.canStart)
        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertTrue(scanRunning)
        assertFalse(pauses.release(advertising))
    }

    @Test
    fun connectFinishingDuringAdvertisingCannotResumeScanning() {
        assertTrue(scanPause.pauseBeforeConnect())
        val advertising = pauses.acquire(running = false)
        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertFalse(scanRunning)
        assertTrue(pauses.release(advertising))
    }

    @Test
    fun newSubscriptionWaitsForConnectionEvenWhenInitiallyIdle() {
        scanRunning = false
        pauses.requested = false
        assertFalse(scanPause.pauseBeforeConnect())
        pauses.requested = true
        assertFalse(pauses.canStart)
        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertTrue(scanRunning)
    }

    @Test
    fun unsubscribingDuringConnectionPreventsRestart() {
        assertTrue(scanPause.pauseBeforeConnect())
        pauses.requested = false
        scanPause.resumeIfNoneConnecting(anyConnecting = false)
        assertFalse(scanRunning)
        assertTrue(resumed.isEmpty())
    }
}
