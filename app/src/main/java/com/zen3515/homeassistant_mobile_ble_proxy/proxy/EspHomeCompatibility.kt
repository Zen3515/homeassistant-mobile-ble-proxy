package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/** ESPHome protocol compatibility advertised by this Android proxy. */
object EspHomeCompatibility {
    const val UPSTREAM_COMMIT = "fb2f3ac638839550a0f93b309a1e40687d3c3b0c"
    const val VERSION = "2026.12.3-android"
    const val API_VERSION_MAJOR = 1
    const val API_VERSION_MINOR = 20
    internal const val NOISE_PROTOCOL_NAME = "Noise_NNpsk0_25519_ChaChaPoly_SHA256"
}
