package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import com.zen3515.homeassistant_mobile_ble_proxy.proxy.GattConnectRetryPolicy.Retry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GattConnectRetryPolicyTest {
    private val device = 0xC55C1B2523C3L

    @Test
    fun `status 133 while connecting is retried twice, the last time with autoConnect`() {
        val policy = GattConnectRetryPolicy(maxRetries = 2)

        assertEquals(Retry(attempt = 1, autoConnect = false), policy.onDisconnected(device, 133, wasConnecting = true))
        assertEquals(Retry(attempt = 2, autoConnect = true), policy.onDisconnected(device, 133, wasConnecting = true))
        assertNull(policy.onDisconnected(device, 133, wasConnecting = true))
    }

    @Test
    fun `the next connect request after giving up gets its retries again`() {
        val policy = GattConnectRetryPolicy(maxRetries = 2)
        repeat(3) { policy.onDisconnected(device, 133, wasConnecting = true) }

        assertEquals(Retry(attempt = 1, autoConnect = false), policy.onDisconnected(device, 133, wasConnecting = true))
    }

    @Test
    fun `a connection that succeeds starts the count again`() {
        val policy = GattConnectRetryPolicy(maxRetries = 2)
        policy.onDisconnected(device, 133, wasConnecting = true)

        policy.onConnected(device)

        assertEquals(Retry(attempt = 1, autoConnect = false), policy.onDisconnected(device, 133, wasConnecting = true))
    }

    @Test
    fun `other failures, and a 133 after the link was up, are not retried`() {
        val policy = GattConnectRetryPolicy(maxRetries = 2)

        assertNull(policy.onDisconnected(device, 147, wasConnecting = true))
        assertNull(policy.onDisconnected(device, 19, wasConnecting = true))
        assertNull(policy.onDisconnected(device, 133, wasConnecting = false))
    }
}
