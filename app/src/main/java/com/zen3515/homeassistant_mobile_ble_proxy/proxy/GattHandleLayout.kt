package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import java.util.UUID

/** The ordered attributes behind a table of synthetic handles. */
internal data class GattHandleLayout(
    val services: List<Service>,
) {
    data class Service(
        val uuid: UUID,
        val type: Int,
        val instanceId: Int,
        val characteristics: List<Characteristic>,
    )

    data class Characteristic(
        val uuid: UUID,
        val instanceId: Int,
        val properties: Int,
        val descriptors: List<UUID>,
    )

    val handleCount: Long
        get() = services.sumOf { service ->
            1L + service.characteristics.sumOf { 1L + it.descriptors.size }
        }

    fun matches(previous: GattHandleLayout): Boolean {
        if (this != previous) {
            return false
        }
        if (services.distinctBy { Triple(it.uuid, it.type, it.instanceId) }.size != services.size) {
            return false
        }
        // Android exposes no public descriptor instance ID to distinguish duplicate UUIDs.
        return services.all { service ->
            service.characteristics.distinctBy { it.uuid to it.instanceId }.size == service.characteristics.size &&
                service.characteristics.all { characteristic ->
                    characteristic.descriptors.toSet().size == characteristic.descriptors.size
                }
        }
    }
}

internal data class GattHandleTable(
    val layout: GattHandleLayout,
    val firstHandle: Int,
)

/** Retires synthetic ranges for the lifetime of the Android process. */
internal class GattHandleAllocator(firstHandle: Int = 1) {
    private var nextHandle = firstHandle.toLong()

    init {
        require(firstHandle > 0)
    }

    @Synchronized
    fun allocate(layout: GattHandleLayout, previous: GattHandleTable?): GattHandleTable? {
        if (previous != null && layout.matches(previous.layout)) {
            return previous
        }

        val count = layout.handleCount
        if (count == 0L || nextHandle + count - 1 > Int.MAX_VALUE) {
            return null
        }
        val table = GattHandleTable(layout, firstHandle = nextHandle.toInt())
        nextHandle += count
        return table
    }
}
