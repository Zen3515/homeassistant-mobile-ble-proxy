package com.zen3515.homeassistant_mobile_ble_proxy.proxy

internal enum class GattServiceCachePolicy(val logLabel: String) {
    LEGACY("legacy"),
    PREFER_PLATFORM_CACHE("prefer-cache"),
    FORCE_DISCOVERY("force-discovery");

    val allowsPlatformCache: Boolean
        get() = this != FORCE_DISCOVERY

    /** On v3 connections the client writes the CCCD itself after a notify request, as with ESPHome proxies. */
    val clientWritesCccd: Boolean
        get() = this != LEGACY
}

/**
 * Tracks when an ESPHome Bluetooth connection may be reported as ready.
 *
 * V3 clients can use cached handles immediately after the ready response.
 * The current Android session must be able to resolve those handles first.
 * Legacy clients can still connect before requesting services.
 */
internal class GattConnectionReadyGate(
    private val cachePolicy: GattServiceCachePolicy,
) {
    var isReady: Boolean = false
        private set

    fun onLinkConnected(platformServicesLoaded: Boolean): Boolean =
        when (cachePolicy) {
            GattServiceCachePolicy.LEGACY -> markReady()
            GattServiceCachePolicy.PREFER_PLATFORM_CACHE -> platformServicesLoaded && markReady()
            GattServiceCachePolicy.FORCE_DISCOVERY -> false
        }

    fun onServicesDiscovered(): Boolean = markReady()

    private fun markReady(): Boolean {
        if (isReady) {
            return false
        }
        isReady = true
        return true
    }
}
