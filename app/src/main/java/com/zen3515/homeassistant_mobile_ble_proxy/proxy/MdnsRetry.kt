package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/** Keep the earliest refresh. A null result leaves the existing job in place. */
internal fun mdnsRefreshDelayMs(nowMs: Long, pendingAtMs: Long?, requestedDelayMs: Long): Long? {
    if (pendingAtMs == null) return requestedDelayMs
    // Elapsed time can advance past the deadline while a coroutine is still delayed.
    if (pendingAtMs <= nowMs) return 0L
    return requestedDelayMs.takeIf { it < pendingAtMs - nowMs }
}

/** Keep retry deadlines per network/address so a failed VPN cannot block a working fallback. */
internal class MdnsRetry<T> {
    private data class Failure(val delayMs: Long, val retryAtMs: Long)
    private val failures = mutableMapOf<T, Failure>()

    fun failed(endpoint: T, nowMs: Long): Long {
        val delayMs = failures[endpoint]?.let { (it.delayMs * 2).coerceAtMost(60_000L) } ?: 5_000L
        failures[endpoint] = Failure(delayMs, nowMs + delayMs)
        return delayMs
    }

    fun announced(endpoint: T) {
        failures.remove(endpoint)
    }

    fun clear() {
        failures.clear()
    }

    fun select(
        mode: NsdInterfaceMode,
        transportOrder: List<NsdAdvertiseTransport>,
        candidates: List<NsdEndpointCandidate<T>>,
        nowMs: Long,
    ): T? {
        failures.keys.retainAll(candidates.map { it.endpoint }.toSet())
        // Only an explicit order authorizes switching transports on a multicast error.
        // Automatic follows Android's default even if the VPN blocks multicast.
        fun ready(endpoint: T) = (failures[endpoint]?.retryAtMs ?: 0L) <= nowMs
        if (mode == NsdInterfaceMode.PREFERRED) {
            return NsdEndpointSelectionPolicy.chooseEndpoint(
                mode, transportOrder, candidates.filter { ready(it.endpoint) },
            )
        }
        return NsdEndpointSelectionPolicy.chooseEndpoint(mode, transportOrder, candidates)?.takeIf(::ready)
    }

    fun nextRetryMs(nowMs: Long): Long? = failures.values
        .mapNotNull { (it.retryAtMs - nowMs).takeIf { remaining -> remaining > 0 } }
        .minOrNull()
}
