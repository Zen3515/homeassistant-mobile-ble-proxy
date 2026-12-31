package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import com.zen3515.homeassistant_mobile_ble_proxy.proxy.NsdAdvertiseTransport.CELLULAR
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.NsdAdvertiseTransport.VPN
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.NsdAdvertiseTransport.WIFI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MdnsRetryTest {
    private val retries = MdnsRetry<String>()
    private val vpn = NsdEndpointCandidate("vpn", setOf(VPN), isActiveNetwork = true)
    private val wifi = NsdEndpointCandidate("wifi", setOf(WIFI), isActiveNetwork = false)
    private val cell = NsdEndpointCandidate("cell", setOf(CELLULAR), isActiveNetwork = false)
    private val available = listOf(vpn, wifi, cell)

    @Test
    fun callbackBurstCannotKeepDeferringDiscovery() {
        assertEquals(500L, mdnsRefreshDelayMs(0L, null, 500L))
        for (now in 1L..499L) {
            assertNull(mdnsRefreshDelayMs(now, 500L, 500L))
        }
        assertNull(mdnsRefreshDelayMs(100L, 500L, 30_000L))
    }

    @Test
    fun availabilityAdvancesALongRetryAndRunsAnOverdueRetryImmediately() {
        assertEquals(500L, mdnsRefreshDelayMs(100L, 30_000L, 500L))
        assertEquals(0L, mdnsRefreshDelayMs(5_000L, 5_000L, 500L))
        assertEquals(0L, mdnsRefreshDelayMs(9_000L, 5_000L, 500L))
    }

    private fun preferred(
        order: List<NsdAdvertiseTransport> = NsdAdvertiseDefaults.transportOrder,
        candidates: List<NsdEndpointCandidate<String>> = available,
        now: Long = 0L,
    ) = retries.select(NsdInterfaceMode.PREFERRED, order, candidates, now)

    @Test
    fun unreachableVpnFallsBackEvenWhileAndroidStillListsIt() {
        assertEquals("vpn", preferred())
        retries.failed("vpn", 0)
        assertEquals("wifi", preferred())
        assertEquals("cell", preferred(listOf(VPN, CELLULAR, WIFI)))
        assertEquals("cell", preferred(listOf(VPN, CELLULAR)))
        assertNull(preferred(listOf(VPN)))
        assertEquals("vpn", preferred(now = 5_000))
    }

    @Test
    fun networkLossClearsOldFailuresAndRestoresVpnOnReconnection() {
        retries.failed("vpn", 0)
        assertEquals("wifi", preferred(candidates = listOf(cell, wifi)))
        assertNull(retries.nextRetryMs(0))
        assertEquals("vpn", preferred(now = 10))
        retries.failed("vpn", 20)
        val newVpn = vpn.copy(endpoint = "new vpn address")
        assertEquals(newVpn.endpoint, preferred(candidates = listOf(wifi, newVpn), now = 30))
    }

    @Test
    fun allFailedNetworksWaitForTheEarliestRetryWithoutLooping() {
        retries.failed("vpn", 0)
        retries.failed("wifi", 100)
        assertEquals("cell", preferred(now = 200))
        retries.failed("cell", 200)
        assertNull(preferred(now = 300))
        assertEquals(4_700L, retries.nextRetryMs(300))
        assertEquals("vpn", preferred(now = 5_000))
        assertEquals(10_000L, retries.failed("vpn", 5_000))
        assertEquals(100L, retries.nextRetryMs(5_000))
        assertEquals("wifi", preferred(now = 5_100))
    }

    @Test
    fun automaticFollowsAndroidAndRestrictedModesNeverBroadenOnFailure() {
        retries.failed("vpn", 0)
        val order = NsdAdvertiseDefaults.transportOrder
        assertNull(retries.select(NsdInterfaceMode.AUTO, order, available, 0))
        val switched = listOf(cell, wifi.copy(isActiveNetwork = true))
        assertEquals("wifi", retries.select(NsdInterfaceMode.AUTO, order, switched, 1))
        retries.failed("wifi", 1)
        assertNull(retries.select(NsdInterfaceMode.WIFI, order, available, 1))
        assertNull(retries.select(NsdInterfaceMode.DISABLED, order, available, 1))
        assertEquals("cell", retries.select(NsdInterfaceMode.CELLULAR, order, available, 1))
        retries.failed("cell", 1)
        assertNull(retries.select(NsdInterfaceMode.CELLULAR, order, available, 1))
    }

    @Test
    fun successfulAnnouncementAndShutdownResetBackoff() {
        var now = 0L
        for (delay in listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L)) {
            assertEquals(delay, retries.failed("vpn", now))
            now += delay
        }
        retries.announced("vpn")
        assertEquals(5_000L, retries.failed("vpn", now))
        retries.clear()
        assertNull(retries.nextRetryMs(now))
        assertEquals("vpn", preferred(now = now))
    }
}
