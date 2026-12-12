package com.zen3515.homeassistant_mobile_ble_proxy.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxySettings

// Retain the edit session across rotation, including incomplete numeric input and filter patterns.
internal class ProxyEditorState : ViewModel() {
    var baseline by mutableStateOf<ProxySettings?>(null)
        private set
    var draft by mutableStateOf(ProxySettings())
    var port by mutableStateOf("")
    var flush by mutableStateOf("")
    var dedup by mutableStateOf("")
    var discovery by mutableStateOf("")
    var watchdog by mutableStateOf("")
    var lowRate by mutableStateOf("")

    fun open(settings: ProxySettings) {
        baseline = settings
        draft = settings
        port = settings.apiPort.toString()
        flush = settings.advertisementFlushIntervalMs.toString()
        dedup = settings.advertisementDedupWindowMs.toString()
        discovery = settings.advertisementDiscoveryThrottleIntervalMs.toString()
        watchdog = settings.scannerHealthCheckIntervalMs.toString()
        lowRate = settings.scannerLowRateConsecutiveChecks.toString()
    }

    fun editedSettings(): ProxySettings = draft.copy(
        apiPort = port.toIntOrNull() ?: draft.apiPort,
        advertisementFlushIntervalMs = flush.toIntOrNull() ?: draft.advertisementFlushIntervalMs,
        advertisementDedupWindowMs = dedup.toIntOrNull() ?: draft.advertisementDedupWindowMs,
        advertisementDiscoveryThrottleIntervalMs = discovery.toIntOrNull() ?: draft.advertisementDiscoveryThrottleIntervalMs,
        scannerHealthCheckIntervalMs = watchdog.toIntOrNull() ?: draft.scannerHealthCheckIntervalMs,
        scannerLowRateConsecutiveChecks = lowRate.toIntOrNull() ?: draft.scannerLowRateConsecutiveChecks,
    )
}
