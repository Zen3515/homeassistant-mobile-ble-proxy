package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/** Main-thread reservations for the scan-settle and retry delays. */
internal class PendingGattConnects(
    private val postDelayed: (Runnable, Long) -> Boolean,
    private val removeCallback: (Runnable) -> Unit,
) {
    private val pending = linkedMapOf<Long, Runnable>()
    val addresses: Set<Long> get() = pending.keys

    fun schedule(address: Long, delayMs: Long, start: () -> Unit): Boolean {
        check(address !in pending)
        val callback = object : Runnable {
            override fun run() {
                if (pending[address] !== this) return
                pending.remove(address)
                start()
            }
        }
        pending[address] = callback
        if (postDelayed(callback, delayMs)) return true
        pending.remove(address)
        return false
    }

    fun cancel(address: Long): Boolean {
        val callback = pending.remove(address) ?: return false
        removeCallback(callback)
        return true
    }

    fun cancelAll() {
        val callbacks = pending.values.toList()
        pending.clear()
        callbacks.forEach(removeCallback)
    }
}
