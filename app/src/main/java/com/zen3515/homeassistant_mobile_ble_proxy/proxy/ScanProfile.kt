package com.zen3515.homeassistant_mobile_ble_proxy.proxy

enum class ScanProfile {
    UNLOCKED_BROAD,
    LOCKED_TARGETED,
    LOCKED_BROAD_FALLBACK;

    // With just a minute-interval sensor in range, the broad scan's 45-second
    // timeout would restart Android scanning between every pair of readings.
    internal fun silenceTimeoutMs(defaultMs: Long): Long =
        if (this == LOCKED_TARGETED) maxOf(defaultMs, 120_000L) else defaultMs
}

/** Android requires every field on one ScanFilter to match the same advertisement. */
internal sealed interface LockScreenFilter {
    data class Address(val mac: String) : LockScreenFilter
    data class Name(val name: String) : LockScreenFilter

    companion object {
        fun forTargets(targets: List<ManagedTargetDevice>): List<LockScreenFilter> {
            return targets.filter { it.enableLockScreenScan }.mapNotNull { target ->
                // A learned name may only occur in scan responses. Never require it alongside a MAC.
                if (target.macAddress.isNotBlank()) {
                    ProxyIdentity.normalizeMacAddress(target.macAddress)?.let(::Address)
                } else {
                    target.name.trim().takeIf { it.isNotEmpty() }?.let(::Name)
                }
            }.distinct()
        }
    }
}
