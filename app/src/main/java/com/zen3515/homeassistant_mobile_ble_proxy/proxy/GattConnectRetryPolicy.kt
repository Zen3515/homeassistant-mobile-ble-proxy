package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/**
 * Android often fails a first connection with status 133. A connection that fails with 133 while
 * connecting is tried again up to [maxRetries] times. The last try uses autoConnect, which waits
 * for the device to advertise.
 */
internal class GattConnectRetryPolicy(private val maxRetries: Int) {
    data class Retry(val attempt: Int, val autoConnect: Boolean)

    private val retriesByAddress = mutableMapOf<Long, Int>()

    /** Returns the retry to make, or null when the failure is final. */
    fun onDisconnected(address: Long, status: Int, wasConnecting: Boolean): Retry? {
        val retries = retriesByAddress[address] ?: 0
        if (status != GATT_ERROR || !wasConnecting || retries >= maxRetries) {
            retriesByAddress.remove(address)
            return null
        }
        val attempt = retries + 1
        retriesByAddress[address] = attempt
        return Retry(attempt = attempt, autoConnect = attempt == maxRetries)
    }

    fun onConnected(address: Long) {
        retriesByAddress.remove(address)
    }

    private companion object {
        const val GATT_ERROR = 133
    }
}
