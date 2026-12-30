package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/**
 * Android often fails a first connection with status 133, and the second try usually works.
 * A connection that fails with 133 while connecting is tried once more.
 */
internal class GattConnectRetryPolicy {
    private val retriedAddresses = mutableSetOf<Long>()

    /** Returns true when the connection should be tried once more. */
    fun onDisconnected(address: Long, status: Int, wasConnecting: Boolean): Boolean {
        if (status == GATT_ERROR && wasConnecting && address !in retriedAddresses) {
            retriedAddresses += address
            return true
        }
        retriedAddresses -= address
        return false
    }

    /** Also release retry state for requests that terminate without an Android callback. */
    fun reset(address: Long) {
        retriedAddresses -= address
    }

    private companion object {
        const val GATT_ERROR = 133
    }
}
