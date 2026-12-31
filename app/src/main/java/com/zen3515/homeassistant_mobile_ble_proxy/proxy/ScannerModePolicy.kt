package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/** The most recent request from a connected client takes priority over the saved default. */
internal class ScannerModePolicy<Client>(var defaultMode: ScannerMode) {
    private val requests = linkedMapOf<Client, ScannerMode>()

    val effectiveMode: ScannerMode get() = requests.values.lastOrNull() ?: defaultMode

    fun setClientMode(client: Client, mode: ScannerMode) {
        requests.remove(client)
        requests[client] = mode
    }

    fun disconnect(client: Client) {
        requests.remove(client)
    }
}
