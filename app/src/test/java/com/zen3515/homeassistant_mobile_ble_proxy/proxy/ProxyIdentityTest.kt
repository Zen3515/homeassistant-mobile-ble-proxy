package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyIdentityTest {

    @Test
    fun `normalizeMacAddress accepts common formats`() {
        assertEquals("AA:BB:CC:DD:EE:FF", ProxyIdentity.normalizeMacAddress("aa:bb:cc:dd:ee:ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", ProxyIdentity.normalizeMacAddress("aa-bb-cc-dd-ee-ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", ProxyIdentity.normalizeMacAddress("aabbccddeeff"))
    }

    @Test
    fun `normalizeMacAddress rejects invalid values`() {
        assertNull(ProxyIdentity.normalizeMacAddress(""))
        assertNull(ProxyIdentity.normalizeMacAddress("aa:bb:cc"))
        assertNull(ProxyIdentity.normalizeMacAddress("zz:bb:cc:dd:ee:ff"))
    }

    @Test
    fun `macToLong converts canonical mac`() {
        assertEquals(0xAABBCCDDEEFFL, ProxyIdentity.macToLong("AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun `isRandomStaticAddress is true only when the top two bits are 11`() {
        assertTrue(ProxyIdentity.isRandomStaticAddress("C5:5C:1B:25:23:C3"))
        assertTrue(ProxyIdentity.isRandomStaticAddress("FF:00:00:00:00:00"))
        assertFalse(ProxyIdentity.isRandomStaticAddress("BF:FF:FF:FF:FF:FF"))
        assertFalse(ProxyIdentity.isRandomStaticAddress("7A:11:22:33:44:55"))
    }

    @Test
    fun `sanitizeServiceName strips unsupported chars and limits length`() {
        assertEquals("android_ble_proxy", ProxyIdentity.sanitizeServiceName(""))
        assertEquals("proxy_name_1", ProxyIdentity.sanitizeServiceName("proxy name#1"))

        val longName = "a".repeat(100)
        assertEquals(63, ProxyIdentity.sanitizeServiceName(longName).length)
    }
}

