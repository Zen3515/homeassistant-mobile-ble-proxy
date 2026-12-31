package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LockScreenFilterTest {
    private val learned = ManagedTargetDevice("a", macAddress = "aa-bb-cc-dd-ee-ff", name = "Sensor")

    @Test
    fun targetedScansAllowMinuteIntervalSensorsAndRetainLongerTimeouts() {
        assertEquals(120_000L, ScanProfile.LOCKED_TARGETED.silenceTimeoutMs(45_000L))
        assertEquals(180_000L, ScanProfile.LOCKED_TARGETED.silenceTimeoutMs(180_000L))
        assertEquals(45_000L, ScanProfile.UNLOCKED_BROAD.silenceTimeoutMs(45_000L))
        assertEquals(45_000L, ScanProfile.LOCKED_BROAD_FALLBACK.silenceTimeoutMs(45_000L))
    }

    @Test
    fun namedDeviceWithMacDoesNotRequireANameOnEveryPacket() {
        val targets = listOf(learned, learned.copy(id = "b", name = "Changed", macAddress = "AABBCCDDEEFF"))
        assertEquals(listOf(LockScreenFilter.Address("AA:BB:CC:DD:EE:FF")), LockScreenFilter.forTargets(targets))
        assertEquals(1, BluetoothScanEngine.platformEligibleTargetCount(targets))
    }

    @Test
    fun nameOnlyTargetsStillUseAnExactNameAndCanCoexistWithAMac() {
        val nameOnly = learned.copy(id = "b", macAddress = "", name = " Sensor ")
        val targets = listOf(learned, nameOnly, nameOnly.copy(id = "c", name = "Sensor"))
        assertEquals(
            listOf(LockScreenFilter.Address("AA:BB:CC:DD:EE:FF"), LockScreenFilter.Name("Sensor")),
            LockScreenFilter.forTargets(targets),
        )
        assertEquals(2, BluetoothScanEngine.platformEligibleTargetCount(targets))
    }

    @Test
    fun disabledBlankOrMalformedEntriesDoNotCreateBroaderFilters() {
        val targets = listOf(
            learned.copy(enableLockScreenScan = false),
            learned.copy(macAddress = "invalid"),
            learned.copy(macAddress = "", name = "  "),
        )
        assertTrue(LockScreenFilter.forTargets(targets).isEmpty())
        assertEquals(0, BluetoothScanEngine.platformEligibleTargetCount(targets))
    }
}
