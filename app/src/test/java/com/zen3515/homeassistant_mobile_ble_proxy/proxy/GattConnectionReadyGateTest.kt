package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GattConnectionReadyGateTest {
    @Test
    fun onlyLegacyConnectionsLeaveTheCccdWriteToTheProxy() {
        assertFalse(GattServiceCachePolicy.LEGACY.clientWritesCccd)
        assertTrue(GattServiceCachePolicy.PREFER_PLATFORM_CACHE.clientWritesCccd)
        assertTrue(GattServiceCachePolicy.FORCE_DISCOVERY.clientWritesCccd)
    }

    @Test
    fun legacyConnectionCanRequestServicesAfterLinkUp() {
        val gate = GattConnectionReadyGate(GattServiceCachePolicy.LEGACY)

        assertTrue(gate.onLinkConnected(platformServicesLoaded = false))
        assertTrue(gate.isReady)
        assertFalse(gate.onLinkConnected(platformServicesLoaded = false))
        assertFalse(gate.onServicesDiscovered())
    }

    @Test
    fun cachedConnectionIsReadyAtLinkUpWithLocalServiceTable() {
        val gate = GattConnectionReadyGate(GattServiceCachePolicy.PREFER_PLATFORM_CACHE)

        assertTrue(gate.onLinkConnected(platformServicesLoaded = true))
        assertTrue(gate.isReady)
        assertFalse(gate.onLinkConnected(platformServicesLoaded = true))
        assertFalse(gate.onServicesDiscovered())
    }

    @Test
    fun cachedConnectionWaitsForDiscoveryWithoutLocalServiceTable() {
        val gate = GattConnectionReadyGate(GattServiceCachePolicy.PREFER_PLATFORM_CACHE)

        assertFalse(gate.onLinkConnected(platformServicesLoaded = false))
        assertFalse(gate.isReady)

        assertTrue(gate.onServicesDiscovered())
        assertTrue(gate.isReady)
        assertFalse(gate.onServicesDiscovered())
    }

    @Test
    fun forceDiscoveryWaitsEvenWithLocalServiceTable() {
        val gate = GattConnectionReadyGate(GattServiceCachePolicy.FORCE_DISCOVERY)

        assertFalse(gate.onLinkConnected(platformServicesLoaded = true))
        assertFalse(gate.isReady)

        assertTrue(gate.onServicesDiscovered())
        assertTrue(gate.isReady)
        assertFalse(gate.onServicesDiscovered())
    }
}
