package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GattOperationSlotTest {
    private val pending = mutableListOf<Runnable>()
    private val slot = GattOperationSlot<String>(
        DisconnectWatchdog(30_000L, { job, _ -> pending += job }, { pending -= it }),
    )

    @Test
    fun `client leaving suppresses delivery but cannot free the Android operation early`() {
        slot.begin("write") { error("unexpected timeout") }
        slot.detach()
        assertTrue(slot.detached)
        assertEquals("write", slot.current)
        assertThrows(IllegalStateException::class.java) { slot.begin("read") {} }
        slot.finish()
        assertTrue(pending.isEmpty())
        assertNull(slot.current)
        slot.begin("read") {}
        assertFalse(slot.detached)
    }

    @Test
    fun `late timeout cannot retire a replacement operation`() {
        slot.begin("read") { error("cancelled timeout") }
        val stale = pending.single()
        slot.finish()
        slot.begin("notify") { error("early timeout") }
        stale.run()
        assertEquals("notify", slot.current)
        assertEquals(1, pending.size)
    }

    @Test
    fun `missing callback retires even a detached operation exactly once`() {
        var timeouts = 0
        slot.begin("write") {
            assertEquals("write", slot.current)
            timeouts++
            slot.finish()
        }
        slot.detach()
        val timer = pending.single()
        repeat(2) { timer.run() }
        assertEquals(1, timeouts)
        assertNull(slot.current)
    }
}
