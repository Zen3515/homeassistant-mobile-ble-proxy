package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/**
 * Android can silently reject a sixth BLE scan start in 30 seconds. Keep a small
 * margin for the time between calling startScan and registration by Bluetooth.
 */
internal class ScanStartWindow(
    private val bootCount: Int = 0,
    saved: String? = null,
    private val persist: ((String) -> Unit)? = null,
) {
    private val starts = ArrayDeque<Long>(MAX_STARTS)

    init {
        // elapsedRealtime timestamps only make sense within the same boot.
        if (saved != null && saved.substringBefore(':').toIntOrNull() == bootCount) {
            starts.addAll(
                saved.substringAfter(':', "").split(',').mapNotNull { it.toLongOrNull() }
                    .filter { it >= 0L }.sorted().takeLast(MAX_STARTS),
            )
        }
    }

    /** A deferred request consumes no slot. Call again when its delay has elapsed. */
    @Synchronized
    fun reserveOrDelayMs(nowMs: Long): Long {
        while (starts.isNotEmpty() && starts.last() > nowMs) starts.removeLast()
        while (starts.isNotEmpty() && nowMs - starts.first() >= WINDOW_MS) {
            starts.removeFirst()
        }
        if (starts.size == MAX_STARTS) return WINDOW_MS - (nowMs - starts.first())
        starts.addLast(nowMs)
        persist?.invoke("$bootCount:${starts.joinToString(",")}")
        return 0L
    }

    private companion object {
        const val MAX_STARTS = 5
        const val WINDOW_MS = 30_500L
    }
}
