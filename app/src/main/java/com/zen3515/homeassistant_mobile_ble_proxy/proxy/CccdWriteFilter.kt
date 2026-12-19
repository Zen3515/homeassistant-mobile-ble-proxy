package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import java.util.IdentityHashMap

/**
 * Remembers the CCCD values written on one connection, to spot a write that only repeats one.
 *
 *     0x0200 (indications on), then 0x0200 again   →  a repeat
 *     0x0200, then 0x0000 (off)                    →  not a repeat
 *
 * Home Assistant writes the CCCD again after a notify request has set it, and Matter devices
 * disconnect on that repeat.
 */
internal class CccdWriteFilter<D : Any> {
    private val writtenValues = IdentityHashMap<D, ByteArray>()

    fun isRepeat(descriptor: D, value: ByteArray): Boolean = writtenValues[descriptor] contentEquals value

    fun onWrite(descriptor: D, value: ByteArray) {
        writtenValues[descriptor] = value.copyOf()
    }
}
