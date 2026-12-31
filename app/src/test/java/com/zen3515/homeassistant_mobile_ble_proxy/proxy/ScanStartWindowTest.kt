package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Test

class ScanStartWindowTest {
    private val starts = ScanStartWindow()

    @Test
    fun restartingTheAppPreservesRecentStartsAndTheOriginalDeadline() {
        var history: String? = null
        val first = ScanStartWindow(7, history) { history = it }
        repeat(3) { assertEquals(0L, first.reserveOrDelayMs(it * 1_000L)) }
        val second = ScanStartWindow(7, history) { history = it }
        assertEquals(0L, second.reserveOrDelayMs(20_000))
        assertEquals(0L, second.reserveOrDelayMs(21_000))
        assertEquals(8_500L, second.reserveOrDelayMs(22_000))
        val third = ScanStartWindow(7, history)
        assertEquals(0L, third.reserveOrDelayMs(30_500))
        assertEquals(1_000L, third.reserveOrDelayMs(30_500))
    }

    @Test
    fun rebootOrInvalidHistoryDoesNotBlockNewScans() {
        val rebooted = ScanStartWindow(8, "7:1000,1000,1000,1000,1000")
        val invalid = ScanStartWindow(7, "7:0,invalid,-5,999999999,1000")
        repeat(5) {
            assertEquals(0L, rebooted.reserveOrDelayMs(1_500))
            assertEquals(0L, invalid.reserveOrDelayMs(100_000))
        }
    }

    @Test
    fun repeatedRequestsWaitForTheOldestStartWithoutMovingTheDeadline() {
        repeat(5) { assertEquals(0L, starts.reserveOrDelayMs(it * 1_000L)) }
        assertEquals(25_500L, starts.reserveOrDelayMs(5_000))
        assertEquals(500L, starts.reserveOrDelayMs(30_000))
        assertEquals(1L, starts.reserveOrDelayMs(30_499))
        assertEquals(0L, starts.reserveOrDelayMs(30_500))
        assertEquals(1_000L, starts.reserveOrDelayMs(30_500))
        assertEquals(0L, starts.reserveOrDelayMs(31_500))
    }

    @Test
    fun longIdlePeriodRestoresTheWholeWindow() {
        repeat(5) { assertEquals(0L, starts.reserveOrDelayMs(0)) }
        assertEquals(30_500L, starts.reserveOrDelayMs(0))
        repeat(5) { assertEquals(0L, starts.reserveOrDelayMs(86_400_000)) }
        assertEquals(30_500L, starts.reserveOrDelayMs(86_400_000))
    }
}
