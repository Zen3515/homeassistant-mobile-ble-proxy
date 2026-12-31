package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyRuntimeStateTest {
    @After
    fun resetLogcatMirroring() {
        ProxyRuntimeState.setLogcatMirroringEnabled(false)
        ProxyRuntimeState.resetCounters()
    }

    @Test
    fun onlyRunningScansExposeAnActiveMode() {
        ProxyRuntimeState.setScannerState(RuntimeScannerState.RUNNING, ScannerMode.PASSIVE)
        assertEquals(ScannerMode.PASSIVE, ProxyRuntimeState.state.value.activeScannerMode)
        ProxyRuntimeState.setScannerState(RuntimeScannerState.STOPPED, ScannerMode.PASSIVE)
        assertNull(ProxyRuntimeState.state.value.activeScannerMode)
        ProxyRuntimeState.setScannerState(RuntimeScannerState.RUNNING, ScannerMode.ACTIVE)
        ProxyRuntimeState.resetCounters()
        assertNull(ProxyRuntimeState.state.value.activeScannerMode)
    }

    @Test
    fun `logcat mirroring is disabled until explicitly enabled`() {
        ProxyRuntimeState.setLogcatMirroringEnabled(false)
        assertFalse(ProxyRuntimeState.isLogcatMirroringEnabled())

        ProxyRuntimeState.setLogcatMirroringEnabled(true)
        assertTrue(ProxyRuntimeState.isLogcatMirroringEnabled())
    }
}
