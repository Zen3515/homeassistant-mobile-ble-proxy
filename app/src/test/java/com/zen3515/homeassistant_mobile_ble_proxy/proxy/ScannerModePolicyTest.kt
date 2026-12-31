package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Test

class ScannerModePolicyTest {
    private val modes = ScannerModePolicy<String>(ScannerMode.ACTIVE)

    @Test
    fun clientCanSelectPassiveEvenWhenTheSavedDefaultIsActive() {
        modes.setClientMode("ha", ScannerMode.PASSIVE)
        assertEquals(ScannerMode.PASSIVE, modes.effectiveMode)
        modes.disconnect("unrelated")
        assertEquals(ScannerMode.PASSIVE, modes.effectiveMode)
        modes.disconnect("ha")
        assertEquals(ScannerMode.ACTIVE, modes.effectiveMode)
    }

    @Test
    fun editingTheDefaultRespectsAnExistingRequestUntilDisconnect() {
        modes.defaultMode = ScannerMode.PASSIVE
        assertEquals(ScannerMode.PASSIVE, modes.effectiveMode)
        modes.setClientMode("ha", ScannerMode.PASSIVE)
        modes.defaultMode = ScannerMode.ACTIVE
        assertEquals(ScannerMode.PASSIVE, modes.effectiveMode)
        modes.disconnect("ha")
        assertEquals(ScannerMode.ACTIVE, modes.effectiveMode)
    }

    @Test
    fun latestConnectedClientRequestWins() {
        modes.setClientMode("ha", ScannerMode.ACTIVE)
        modes.setClientMode("second", ScannerMode.PASSIVE)
        modes.setClientMode("ha", ScannerMode.ACTIVE)
        assertEquals(ScannerMode.ACTIVE, modes.effectiveMode)
        modes.disconnect("ha")
        assertEquals(ScannerMode.PASSIVE, modes.effectiveMode)
    }
}
