package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingGattConnectsTest {
    private val timers = mutableListOf<Runnable>()
    private val queue = PendingGattConnects(
        postDelayed = { timer, _ -> timers.add(timer) },
        removeCallback = { timers.remove(it) },
    )
    private var starts = 0

    @Test
    fun disconnectDuringEitherDelayInvalidatesTheCallbackEvenAfterReconnecting() {
        for (delay in listOf(500L, 1_000L)) {
            assertTrue(queue.schedule(1L, delay) { starts++ })
            val stale = timers.single()
            assertTrue(queue.cancel(1L))
            assertTrue(timers.isEmpty())
            assertTrue(queue.schedule(1L, delay) { starts++ })
            stale.run()
            assertEquals(setOf(1L), queue.addresses)
            assertEquals(0, starts)
            queue.cancel(1L)
        }
    }

    @Test
    fun shutdownCancelsAllPendingRequestsAndRetries() {
        queue.schedule(1L, 500L) { starts++ }
        queue.schedule(2L, 1_000L) { starts++ }
        val stale = timers.toList()
        queue.cancelAll()
        assertTrue(timers.isEmpty())
        stale.forEach { it.run() }
        assertTrue(queue.addresses.isEmpty())
        assertEquals(0, starts)
    }

    @Test
    fun eachTimerReleasesOnlyItsOwnReservationAndRunsOnce() {
        queue.schedule(1L, 500L) { starts++ }
        queue.schedule(2L, 1_000L) { starts++ }
        assertEquals(setOf(1L, 2L), queue.addresses)
        timers.first().run()
        timers.first().run()
        assertEquals(setOf(2L), queue.addresses)
        assertEquals(1, starts)
        assertFalse(queue.cancel(1L))
        timers.last().run()
        assertTrue(queue.addresses.isEmpty())
        assertEquals(2, starts)
    }

    @Test
    fun rejectedTimerDoesNotLeakASlot() {
        val rejected = PendingGattConnects({ _, _ -> false }, {})
        assertFalse(rejected.schedule(1L, 500L) { starts++ })
        assertTrue(rejected.addresses.isEmpty())
        assertEquals(0, starts)
    }
}
