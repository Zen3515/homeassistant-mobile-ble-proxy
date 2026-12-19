package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GattConnectRetryPolicyTest {
    private val device = 0xC55C1B2523C3L

    @Test
    fun `status 133 while connecting is tried once more, then the failure is final`() {
        val policy = GattConnectRetryPolicy()

        assertTrue(policy.onDisconnected(device, 133, wasConnecting = true))
        assertFalse(policy.onDisconnected(device, 133, wasConnecting = true))
    }

    @Test
    fun `the next connect request gets its retry again, after a success or after giving up`() {
        val policy = GattConnectRetryPolicy()
        policy.onDisconnected(device, 133, wasConnecting = true)
        policy.onConnected(device)
        assertTrue(policy.onDisconnected(device, 133, wasConnecting = true))

        policy.onDisconnected(device, 133, wasConnecting = true)
        assertTrue(policy.onDisconnected(device, 133, wasConnecting = true))
    }

    @Test
    fun `other failures, and a 133 after the link was up, are not retried`() {
        val policy = GattConnectRetryPolicy()

        assertFalse(policy.onDisconnected(device, 147, wasConnecting = true))
        assertFalse(policy.onDisconnected(device, 19, wasConnecting = true))
        assertFalse(policy.onDisconnected(device, 133, wasConnecting = false))
    }
}
