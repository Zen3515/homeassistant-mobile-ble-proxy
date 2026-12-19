package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import java.util.IdentityHashMap

/**
 * The CCCD values written on one connection, so a write of a value already set can be spotted.
 *
 *     0x0200 (indications on), then 0x0200 again   →  already set
 *     0x0200, then 0x0000 (off)                    →  not set yet
 */
internal class CccdValues<D : Any> {
    private val valuesByDescriptor = IdentityHashMap<D, ByteArray>()

    fun isAlreadySet(descriptor: D, value: ByteArray): Boolean = valuesByDescriptor[descriptor] contentEquals value

    fun remember(descriptor: D, value: ByteArray) {
        valuesByDescriptor[descriptor] = value.copyOf()
    }
}
