package com.zen3515.homeassistant_mobile_ble_proxy.proxy

/** One token per API session. All changes run on the GATT manager's main thread. */
class GattClient {
    var disconnected = false
        internal set
}

/** Keep a shared peripheral connected until the last client that requested the link leaves. */
internal class GattLinkOwners {
    private val owners = mutableMapOf<Long, MutableSet<GattClient>>()

    fun claim(address: Long, client: GattClient) {
        if (!client.disconnected) owners.getOrPut(address) { mutableSetOf() }.add(client)
    }

    fun owns(address: Long, client: GattClient): Boolean = owners[address]?.contains(client) == true

    /** Capture recipients on the main thread before a later connection can reuse this address. */
    fun recipients(address: Long): Set<GattClient> = owners[address]?.toSet().orEmpty()

    /** The last owner stays registered for the platform disconnect response. */
    fun requestDisconnect(address: Long, client: GattClient): Boolean {
        val clients = owners[address] ?: return false
        if (clients.size == 1 && client in clients) return true
        clients.remove(client)
        return false
    }

    fun retainAllocated(addresses: List<Long>) {
        owners.keys.retainAll(addresses)
    }

    fun release(client: GattClient, disconnected: Boolean): List<Long> {
        if (disconnected) client.disconnected = true
        val unclaimed = mutableListOf<Long>()
        for ((address, clients) in owners) {
            if (clients.remove(client) && clients.isEmpty()) unclaimed.add(address)
        }
        unclaimed.forEach(owners::remove)
        return unclaimed
    }
}

/** Per-link requests that can have more than one listener. Accessed on the GATT main thread. */
internal class GattRequests {
    private val serviceRequesters = mutableSetOf<GattClient>()
    private val subscribers = mutableMapOf<Int, MutableSet<GattClient>>()
    val hasServiceRequesters: Boolean get() = serviceRequesters.isNotEmpty()

    fun requestServices(client: GattClient) {
        serviceRequesters.add(client)
    }

    fun takeServiceRequesters(): Set<GattClient> = serviceRequesters.toSet().also { serviceRequesters.clear() }

    fun hasOtherSubscriber(handle: Int, client: GattClient): Boolean =
        subscribers[handle]?.any { it !== client } == true

    fun setSubscribed(handle: Int, client: GattClient, enable: Boolean) {
        if (enable) {
            subscribers.getOrPut(handle) { mutableSetOf() }.add(client)
        } else {
            val clients = subscribers[handle] ?: return
            clients.remove(client)
            if (clients.isEmpty()) subscribers.remove(handle)
        }
    }

    fun notificationRecipients(handle: Int): Set<GattClient> = subscribers[handle]?.toSet().orEmpty()

    fun detach(client: GattClient) {
        serviceRequesters.remove(client)
        subscribers.values.removeAll { clients ->
            clients.remove(client)
            clients.isEmpty()
        }
    }
}
