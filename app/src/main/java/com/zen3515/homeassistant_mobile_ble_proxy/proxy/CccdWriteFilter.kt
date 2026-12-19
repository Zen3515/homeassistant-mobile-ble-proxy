package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import java.util.IdentityHashMap

/**
 * Remembers the CCCD values written on one connection.
 *
 * Home Assistant writes the CCCD again after a notify request has set it. Matter devices
 * disconnect on that repeat, so a write of the value already set is not sent.
 */
internal class CccdWriteFilter<D : Any> {
    private val writtenValues = IdentityHashMap<D, ByteArray>()

    fun isRepeat(descriptor: D, value: ByteArray): Boolean = writtenValues[descriptor] contentEquals value

    fun onWrite(descriptor: D, value: ByteArray) {
        writtenValues[descriptor] = value.copyOf()
    }
}
