package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import com.zen3515.homeassistant_mobile_ble_proxy.proxy.EspHomeKeepalive.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class EspHomeKeepaliveTest {
    private var now = 0L
    private val keepalive = EspHomeKeepalive { now }

    @Test
    fun unansweredPingClosesAtTheEndOfTheReplyWindow() {
        now = 59_999
        assertEquals(Action.NONE, keepalive.poll())
        now++
        assertEquals(Action.PING, keepalive.poll())
        now = 149_999
        assertEquals(Action.NONE, keepalive.poll())
        now++
        assertEquals(Action.CLOSE, keepalive.poll())
    }

    @Test
    fun anyInboundFrameRestartsTheIdleInterval() {
        now = 60_000
        assertEquals(Action.PING, keepalive.poll())
        now += 89_999
        keepalive.receivedFrame()
        now += 55_000
        assertEquals(Action.NONE, keepalive.poll())
        keepalive.receivedFrame()
        now += 60_000
        assertEquals(Action.PING, keepalive.poll())
    }

    @Test
    fun delayedWatchdogPingsBeforeClosingASilentPeer() {
        now = 300_000
        assertEquals(Action.PING, keepalive.poll())
        now += 85_000
        assertEquals(Action.NONE, keepalive.poll())
    }
}
