package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/**
 * One outstanding Android GATT operation per physical connection. All calls run on the
 * GATT main thread. Leaving a shared link cancels delivery, but the platform is still busy
 * until it sends the callback. A timeout must retire the link before it can be reused.
 */
internal class GattOperationSlot<T : Any>(private val watchdog: DisconnectWatchdog) {
    var current: T? = null
        private set
    var detached = false
        private set

    fun begin(operation: T, onTimeout: () -> Unit) {
        check(current == null)
        current = operation
        watchdog.arm(onTimeout)
    }

    fun detach() {
        if (current != null) detached = true
    }

    fun finish() {
        watchdog.cancel()
        current = null
        detached = false
    }
}
