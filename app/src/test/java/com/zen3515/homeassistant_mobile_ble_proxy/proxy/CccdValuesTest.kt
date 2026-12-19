package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CccdValuesTest {
    private val indications = byteArrayOf(0x02, 0x00)
    private val off = byteArrayOf(0x00, 0x00)

    @Test
    fun `a value written to a descriptor is already set when it comes again`() {
        val cccdValues = CccdValues<String>()
        val descriptor = "C2 CCCD"

        assertFalse(cccdValues.isAlreadySet(descriptor, indications))
        cccdValues.remember(descriptor, indications)

        assertTrue(cccdValues.isAlreadySet(descriptor, byteArrayOf(0x02, 0x00)))
    }

    @Test
    fun `a new value or another descriptor is not already set`() {
        val cccdValues = CccdValues<String>()
        cccdValues.remember("C2 CCCD", indications)

        assertFalse(cccdValues.isAlreadySet("C2 CCCD", off))
        assertFalse(cccdValues.isAlreadySet("other CCCD", indications))
    }
}
