package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import java.net.Socket
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EspHomePendingClientsTest {
    private var now = 0L
    private val pending = EspHomePendingClients { now }

    @Test
    fun failedSetupExpiresWithoutClosingANewerConnection() {
        Socket().use { lostVpn ->
            Socket().use { wifi ->
                assertTrue(pending.begin(lostVpn))
                now = 14_999L
                assertTrue(pending.begin(wifi))
                pending.expireStalled()
                assertFalse(lostVpn.isClosed)
                now++
                pending.expireStalled()
                assertTrue(lostVpn.isClosed)
                assertFalse(pending.finish(lostVpn))
                assertFalse(wifi.isClosed)
                assertTrue(pending.finish(wifi))
            }
        }
    }

    @Test
    fun establishedConnectionIsNoLongerSubjectToSetupTimeout() {
        Socket().use { socket ->
            assertTrue(pending.begin(socket))
            assertTrue(pending.finish(socket))
            now = 86_400_000L
            pending.expireStalled()
            assertFalse(socket.isClosed)
        }
    }

    @Test
    fun shutdownClosesUnfinishedConnectionsAndRejectsLateStarts() {
        Socket().use { opening ->
            Socket().use { late ->
                assertTrue(pending.begin(opening))
                pending.shutdown()
                assertTrue(opening.isClosed)
                assertFalse(pending.finish(opening))
                assertFalse(pending.begin(late))
            }
        }
    }
}
