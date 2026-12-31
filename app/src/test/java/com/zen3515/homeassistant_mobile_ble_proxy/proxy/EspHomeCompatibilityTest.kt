package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EspHomeCompatibilityTest {
    @Test
    fun `compatibility metadata is pinned to the audited upstream revision`() {
        assertEquals("fb2f3ac638839550a0f93b309a1e40687d3c3b0c", EspHomeCompatibility.UPSTREAM_COMMIT)
        assertEquals("2026.12.3-android", EspHomeCompatibility.VERSION)
        assertEquals(1, EspHomeCompatibility.API_VERSION_MAJOR)
        assertEquals(20, EspHomeCompatibility.API_VERSION_MINOR)
        assertEquals(149, EspHomeMessageType.DEVICE_CAPABILITIES_REQUEST)
        assertEquals(150, EspHomeMessageType.DEVICE_CAPABILITIES_RESPONSE)
    }

    @Test
    fun `mdns uses the shared ESPHome compatibility version`() {
        val attributes = buildEspHomeMdnsTxtAttributes(
            macAddress = "AA:BB:CC:DD:EE:FF",
            network = "wifi",
            encryptionEnabled = false,
        )

        assertEquals(EspHomeCompatibility.VERSION, attributes["version"])
        assertTrue(attributes.getValue("version").length <= 32)
        assertEquals("AA:BB:CC:DD:EE:FF", attributes["mac"])
        assertEquals("ESP32", attributes["platform"])
        assertEquals("android", attributes["board"])
        assertEquals("wifi", attributes["network"])
    }

    @Test
    fun `mdns advertises Noise only for an encrypted listener and never offers key provisioning`() {
        val plain = buildEspHomeMdnsTxtAttributes("AA:BB:CC:DD:EE:FF", "wifi", encryptionEnabled = false)
        val encrypted = buildEspHomeMdnsTxtAttributes("AA:BB:CC:DD:EE:FF", "wifi", encryptionEnabled = true)

        assertTrue(plain.keys.none { it.startsWith("api_") })
        assertEquals(plain + ("api_encryption" to "Noise_NNpsk0_25519_ChaChaPoly_SHA256"), encrypted)
    }

    @Test
    fun `connection parameter messages are known but unsupported bit is off by default`() {
        assertEquals(145, EspHomeMessageType.BLUETOOTH_SET_CONNECTION_PARAMS_REQUEST)
        assertEquals(146, EspHomeMessageType.BLUETOOTH_SET_CONNECTION_PARAMS_RESPONSE)
        assertEquals(128, BluetoothProxyFeatureFlags.FEATURE_CONNECTION_PARAMS_SETTING)
        assertEquals(
            0,
            BluetoothProxyFeatureFlags.ACTIVE_FEATURE_FLAGS and
                BluetoothProxyFeatureFlags.FEATURE_CONNECTION_PARAMS_SETTING,
        )
        assertEquals(
            BluetoothProxyFeatureFlags.FEATURE_CONNECTION_PARAMS_SETTING,
            BluetoothProxyFeatureFlags.activeFeatureFlags(connectionParamsSupported = true) and
                BluetoothProxyFeatureFlags.FEATURE_CONNECTION_PARAMS_SETTING,
        )
    }
}
