package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CccdWriteFilterTest {
    private val indications = byteArrayOf(0x02, 0x00)
    private val off = byteArrayOf(0x00, 0x00)

    @Test
    fun `writing the value already set on a descriptor is a repeat`() {
        val filter = CccdWriteFilter<String>()
        val descriptor = "C2 CCCD"

        assertFalse(filter.isRepeat(descriptor, indications))
        filter.onWrite(descriptor, indications)

        assertTrue(filter.isRepeat(descriptor, byteArrayOf(0x02, 0x00)))
    }

    @Test
    fun `a new value or another descriptor still goes to the device`() {
        val filter = CccdWriteFilter<String>()
        filter.onWrite("C2 CCCD", indications)

        assertFalse(filter.isRepeat("C2 CCCD", off))
        assertFalse(filter.isRepeat("other CCCD", indications))
    }
}
