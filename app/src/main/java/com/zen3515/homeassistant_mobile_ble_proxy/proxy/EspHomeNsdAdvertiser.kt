package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import androidx.core.content.getSystemService
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.charset.StandardCharsets
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class EspHomeNsdAdvertiser(
    context: Context,
    private val onError: (String) -> Unit,
    private val onLog: (String) -> Unit = {},
) {
    private val connectivityManager = context.getSystemService<ConnectivityManager>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var announcerJob: Job? = null
    private var endpointRefreshJob: Job? = null
    private var endpointRefreshAtMs = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val lostNetworks = mutableSetOf<Network>()
    private val retries = MdnsRetry<SelectedEndpoint>()
    private var currentRegistration: AdvertisementRegistration? = null
    private var activeEndpoint: SelectedEndpoint? = null
    private var activeGoodbyePacket: ByteArray? = null
    private var activeMulticastAddress: InetAddress? = null
    private var activeSocket: MulticastSocket? = null
    private var announcementGeneration: Long = 0

    @Synchronized
    fun register(settings: ProxySettings, macAddress: String, port: Int) {
        unregister()
        if (settings.nsdInterfaceMode == NsdInterfaceMode.DISABLED) {
            onLog("mDNS advertisement disabled by settings")
            return
        }

        currentRegistration = AdvertisementRegistration(settings, macAddress, port)
        registerNetworkCallbackLocked()
        refreshEndpointLocked(reason = "startup")
    }

    @Synchronized
    fun unregister() {
        val callback = networkCallback
        networkCallback = null
        if (callback != null) {
            runCatching {
                connectivityManager?.unregisterNetworkCallback(callback)
            }.onFailure { error ->
                onLog("mDNS network callback unregister failed: ${error.message}")
            }
        }
        endpointRefreshJob?.cancel()
        endpointRefreshJob = null
        currentRegistration = null
        lostNetworks.clear()
        retries.clear()
        stopActiveAnnouncementLocked()
    }

    fun shutdown() {
        unregister()
        scope.cancel()
    }

    @Synchronized
    private fun refreshEndpointLocked(reason: String) {
        val registration = currentRegistration ?: return
        val settings = registration.settings
        val endpoint = try {
            selectEndpoint(settings.nsdInterfaceMode, settings.nsdTransportOrder)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // A failed Android query (including a reflected getAllNetworks call)
            // is not evidence that the working interface disappeared.
            onLog("Cannot query mDNS networks, retrying in 5s: ${(error.cause ?: error).message}")
            scheduleEndpointRefreshLocked("network query retry", 5_000L)
            return
        }
        if (endpoint == null) {
            // Also recover if Android misses an availability callback during a handover.
            val delayMs = retries.nextRetryMs(SystemClock.elapsedRealtime()) ?: PERIODIC_ANNOUNCE_INTERVAL_MS
            scheduleEndpointRefreshLocked("network recheck", delayMs)
            if (activeEndpoint != null) {
                onLog("mDNS endpoint unavailable after $reason; stopping current announcement")
                stopActiveAnnouncementLocked()
            } else if (reason == "startup") {
                onLog("mDNS waiting for a matching network with an IPv4 address")
            }
            return
        }

        if (settings.nsdInterfaceMode == NsdInterfaceMode.PREFERRED) {
            // A working fallback still needs to recheck the preferred network
            // at its retry deadline, even if Android sends no more callbacks.
            retries.nextRetryMs(SystemClock.elapsedRealtime())?.let {
                scheduleEndpointRefreshLocked("preferred network retry", it)
            }
        }
        if (endpoint == activeEndpoint) return

        val serviceName = ProxyIdentity.sanitizeServiceName(settings.nodeName)
        val hostName = "$serviceName.local"
        val instanceName = "$serviceName.$ESPHOME_SERVICE_TYPE"
        val txtAttributes = buildEspHomeMdnsTxtAttributes(
            macAddress = registration.macAddress,
            network = endpoint.transportLabel,
            encryptionEnabled = settings.espHomeApiEncryptionKey.isNotBlank(),
        )

        // We intentionally bypass Android's NsdManager here:
        // some devices/VPN combinations never deliver registration callbacks,
        // leaving service publish state unknown. Raw mDNS announcements keep behavior deterministic.
        val announcePacket = buildAnnouncementPacket(
            instanceName = instanceName,
            hostName = hostName,
            port = registration.port,
            address = endpoint.ipv4Address,
            txtAttributes = txtAttributes,
            ttlSeconds = RECORD_TTL_SECONDS,
        )
        val goodbyePacket = buildAnnouncementPacket(
            instanceName = instanceName,
            hostName = hostName,
            port = registration.port,
            address = endpoint.ipv4Address,
            txtAttributes = txtAttributes,
            ttlSeconds = 0,
        )
        val multicastAddress = runCatching {
            InetAddress.getByName(MDNS_MULTICAST_IPV4)
        }.getOrElse { error ->
            onError("Unable to resolve mDNS multicast address: ${error.message}")
            return
        }

        // Even a newly available VPN may have no multicast route. Keep a live
        // fallback announced until the first send on the replacement succeeds.
        if (settings.nsdInterfaceMode == NsdInterfaceMode.PREFERRED &&
            activeSocket != null && activeEndpoint?.network !in lostNetworks
        ) {
            try {
                createSocket(endpoint).use { sendPacket(it, announcePacket, multicastAddress) }
            } catch (error: Exception) {
                if (error !is IOException && error !is SecurityException) throw error
                recordFailureLocked(endpoint, error)
                scheduleEndpointRefreshLocked("preferred network still unavailable", NETWORK_RESELECT_DEBOUNCE_MS)
                return
            }
        }
        if (activeEndpoint != null) {
            onLog(
                "mDNS endpoint changed after $reason: " +
                    "${activeEndpoint?.transportLabel}/${activeEndpoint?.ipv4Address?.hostAddress} -> " +
                    "${endpoint.transportLabel}/${endpoint.ipv4Address.hostAddress}",
            )
        }
        stopActiveAnnouncementLocked()

        onLog(
            "mDNS interface mode: ${settings.nsdInterfaceMode.name.lowercase()} " +
                "(order=${settings.nsdTransportOrder.joinToString(">") { it.name.lowercase() }}, " +
                "network=${endpoint.network}, ip=${endpoint.ipv4Address.hostAddress}, transport=${endpoint.transportLabel})",
        )
        onLog(
            "mDNS registration attempt " +
                "(service=$serviceName, type=$ESPHOME_SERVICE_TYPE, port=${registration.port})",
        )
        startAnnouncer(
            endpoint = endpoint,
            announcePacket = announcePacket,
            goodbyePacket = goodbyePacket,
            multicastAddress = multicastAddress,
            instanceName = instanceName,
            servicePort = registration.port,
        )
    }

    private fun startAnnouncer(
        endpoint: SelectedEndpoint,
        announcePacket: ByteArray,
        goodbyePacket: ByteArray,
        multicastAddress: InetAddress,
        instanceName: String,
        servicePort: Int,
    ) {
        val generation = ++announcementGeneration
        activeEndpoint = endpoint
        activeGoodbyePacket = goodbyePacket
        activeMulticastAddress = multicastAddress
        announcerJob = scope.launch {
            try {
                createSocket(endpoint).use { socket ->
                    synchronized(this@EspHomeNsdAdvertiser) {
                        if (generation != announcementGeneration) return@launch
                        activeSocket = socket
                    }
                    repeat(INITIAL_ANNOUNCE_BURST_COUNT) { index ->
                        if (index > 0) delay(INITIAL_ANNOUNCE_BURST_INTERVAL_MS.milliseconds)
                        sendPacket(socket, announcePacket, multicastAddress)
                    }
                    synchronized(this@EspHomeNsdAdvertiser) {
                        if (generation != announcementGeneration) return@launch
                        retries.announced(endpoint)
                    }
                    onLog(
                        "mDNS service announced as $instanceName " +
                            "(type=$ESPHOME_SERVICE_TYPE, port=$servicePort, interval=${PERIODIC_ANNOUNCE_INTERVAL_MS}ms)",
                    )
                    while (isActive) {
                        delay(PERIODIC_ANNOUNCE_INTERVAL_MS.milliseconds)
                        synchronized(this@EspHomeNsdAdvertiser) {
                            if (generation != announcementGeneration) return@launch
                            refreshEndpointLocked("periodic check")
                            if (generation != announcementGeneration) return@launch
                        }
                        sendPacket(socket, announcePacket, multicastAddress)
                    }
                }
            } catch (_: CancellationException) {
                // Normal shutdown path.
            } catch (error: Exception) {
                if (error !is IOException && error !is SecurityException) {
                    onError("mDNS announcer stopped on ${endpoint.network}: ${error.message}")
                    return@launch
                }
                synchronized(this@EspHomeNsdAdvertiser) {
                    // Closing an old socket during a handover may interrupt its send.
                    if (generation != announcementGeneration) return@launch
                    activeSocket = null
                    recordFailureLocked(endpoint, error)
                    refreshEndpointLocked("announcement failed")
                }
            } finally {
                synchronized(this@EspHomeNsdAdvertiser) {
                    if (generation == announcementGeneration) {
                        activeSocket = null
                        activeEndpoint = null
                        activeGoodbyePacket = null
                        activeMulticastAddress = null
                        announcerJob = null
                    }
                }
            }
        }
    }

    private fun recordFailureLocked(endpoint: SelectedEndpoint, error: Exception) {
        val retryMs = retries.failed(endpoint, SystemClock.elapsedRealtime())
        onLog(
            "mDNS announcement failed on ${endpoint.transportLabel} " +
                "(network=${endpoint.network}, ip=${endpoint.ipv4Address.hostAddress}): " +
                "${error.message}. Checking alternatives, retry delay ${retryMs / 1000}s.",
        )
    }

    private fun stopActiveAnnouncementLocked() {
        announcementGeneration += 1
        val socket = activeSocket
        val goodbyePacket = activeGoodbyePacket
        val multicastAddress = activeMulticastAddress
        if (socket != null && goodbyePacket != null && multicastAddress != null) {
            runCatching {
                sendPacket(socket, goodbyePacket, multicastAddress)
            }
        }

        val job = announcerJob
        announcerJob = null
        job?.cancel()
        runCatching {
            activeSocket?.close()
        }.onFailure { error ->
            onError("Unable to close mDNS socket: ${error.message}")
        }
        activeSocket = null
        activeEndpoint = null
        activeGoodbyePacket = null
        activeMulticastAddress = null
    }

    private fun registerNetworkCallbackLocked() {
        val manager = connectivityManager ?: return
        if (networkCallback != null) {
            return
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refresh("network available") { lostNetworks.remove(network) }
            }

            override fun onLost(network: Network) {
                // A network snapshot can still include the VPN after onLost.
                refresh("network lost") { lostNetworks.add(network) }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                refresh("network capabilities changed")
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                refresh("network link properties changed")
            }

            private fun refresh(reason: String, update: () -> Unit = {}) {
                synchronized(this@EspHomeNsdAdvertiser) {
                    if (networkCallback !== this) return
                    update()
                    scheduleEndpointRefreshLocked(reason, NETWORK_RESELECT_DEBOUNCE_MS)
                }
            }
        }
        val requestBuilder = NetworkRequest.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            requestBuilder.clearCapabilities()
        } else {
            requestBuilder.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            requestBuilder.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        val request = requestBuilder.build()

        runCatching {
            manager.registerNetworkCallback(request, callback)
            networkCallback = callback
            onLog("mDNS network change watcher registered")
        }.onFailure { error ->
            onLog("mDNS network change watcher unavailable: ${error.message}")
        }
    }

    private fun scheduleEndpointRefreshLocked(reason: String, delayMs: Long) {
        // Coalesce callbacks without pushing the first deadline into the future.
        val now = SystemClock.elapsedRealtime()
        val pendingAt = endpointRefreshAtMs.takeIf { endpointRefreshJob?.isActive == true }
        val delayUntilRefresh = mdnsRefreshDelayMs(now, pendingAt, delayMs) ?: return
        endpointRefreshJob?.cancel()
        endpointRefreshAtMs = now + delayUntilRefresh
        endpointRefreshJob = scope.launch {
            delay(delayUntilRefresh.milliseconds)
            synchronized(this@EspHomeNsdAdvertiser) {
                if (!isActive) return@launch
                endpointRefreshJob = null
                refreshEndpointLocked(reason)
            }
        }
    }

    private fun createSocket(endpoint: SelectedEndpoint): MulticastSocket {
        val socket = MulticastSocket(null)
        try {
            socket.reuseAddress = true
            try {
                socket.bind(InetSocketAddress(MDNS_PORT))
            } catch (_: SocketException) {
                onLog("mDNS socket bind to :$MDNS_PORT failed, falling back to ephemeral source port")
                socket.bind(InetSocketAddress(0))
            }
            socket.timeToLive = MDNS_PACKET_TTL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                endpoint.network.bindSocket(socket)
            } else {
                socket.networkInterface = NetworkInterface.getByInetAddress(endpoint.ipv4Address)
                    ?: throw SocketException("No multicast interface for ${endpoint.ipv4Address.hostAddress}")
            }
            return socket
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }

    private fun sendPacket(socket: MulticastSocket, payload: ByteArray, multicastAddress: InetAddress) {
        val packet = DatagramPacket(payload, payload.size, multicastAddress, MDNS_PORT)
        socket.send(packet)
    }

    private fun buildAnnouncementPacket(
        instanceName: String,
        hostName: String,
        port: Int,
        address: Inet4Address,
        txtAttributes: Map<String, String>,
        ttlSeconds: Int,
    ): ByteArray {
        val records = listOf(
            DnsRecord(
                name = DNS_SD_META_QUERY,
                type = DNS_TYPE_PTR,
                klass = DNS_CLASS_IN,
                ttl = ttlSeconds,
                rdata = encodeDnsName(ESPHOME_SERVICE_TYPE),
            ),
            DnsRecord(
                name = ESPHOME_SERVICE_TYPE,
                type = DNS_TYPE_PTR,
                klass = DNS_CLASS_IN,
                ttl = ttlSeconds,
                rdata = encodeDnsName(instanceName),
            ),
            DnsRecord(
                name = instanceName,
                type = DNS_TYPE_SRV,
                klass = DNS_CLASS_IN or DNS_CLASS_CACHE_FLUSH,
                ttl = ttlSeconds,
                rdata = buildSrvRdata(port = port, targetHostName = hostName),
            ),
            DnsRecord(
                name = instanceName,
                type = DNS_TYPE_TXT,
                klass = DNS_CLASS_IN or DNS_CLASS_CACHE_FLUSH,
                ttl = ttlSeconds,
                rdata = buildTxtRdata(txtAttributes),
            ),
            DnsRecord(
                name = hostName,
                type = DNS_TYPE_A,
                klass = DNS_CLASS_IN or DNS_CLASS_CACHE_FLUSH,
                ttl = ttlSeconds,
                rdata = address.address,
            ),
        )

        val out = ByteArrayOutputStream(512)
        val data = DataOutputStream(out)
        data.writeShort(0) // transaction id
        data.writeShort(DNS_FLAGS_RESPONSE_AUTHORITATIVE)
        data.writeShort(0) // questions
        data.writeShort(records.size) // answers
        data.writeShort(0) // authority
        data.writeShort(0) // additional
        records.forEach { record ->
            data.write(encodeDnsName(record.name))
            data.writeShort(record.type and 0xFFFF)
            data.writeShort(record.klass and 0xFFFF)
            data.writeInt(record.ttl)
            data.writeShort(record.rdata.size and 0xFFFF)
            data.write(record.rdata)
        }
        data.flush()
        return out.toByteArray()
    }

    private fun buildSrvRdata(port: Int, targetHostName: String): ByteArray {
        val out = ByteArrayOutputStream(256)
        val data = DataOutputStream(out)
        data.writeShort(0) // priority
        data.writeShort(0) // weight
        data.writeShort(port and 0xFFFF)
        data.write(encodeDnsName(targetHostName))
        data.flush()
        return out.toByteArray()
    }

    private fun buildTxtRdata(attributes: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream(256)
        attributes.forEach { (key, value) ->
            val entry = "$key=$value".toByteArray(StandardCharsets.UTF_8)
            if (entry.isEmpty() || entry.size > 255) {
                return@forEach
            }
            out.write(entry.size)
            out.write(entry)
        }
        return out.toByteArray()
    }

    private fun encodeDnsName(name: String): ByteArray {
        val out = ByteArrayOutputStream(128)
        val normalized = name.trimEnd('.')
        normalized
            .split('.')
            .filter { it.isNotEmpty() }
            .forEach { label ->
                val bytes = label.toByteArray(StandardCharsets.UTF_8)
                out.write(bytes.size)
                out.write(bytes)
            }
        out.write(0)
        return out.toByteArray()
    }

    private fun selectEndpoint(
        mode: NsdInterfaceMode,
        transportOrder: List<NsdAdvertiseTransport>,
    ): SelectedEndpoint? {
        val manager = connectivityManager
        if (manager == null) {
            onError("mDNS unavailable: ConnectivityManager is null")
            return null
        }

        val allNetworks = getAllNetworksCompat(manager)
        lostNetworks.retainAll(allNetworks.toSet())
        val endpoints = allNetworks.mapNotNull { network ->
            if (network in lostNetworks) return@mapNotNull null
            val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            val transports = nsdTransports(capabilities)
            val linkProperties = manager.getLinkProperties(network) ?: return@mapNotNull null
            val ipv4Address = linkProperties.linkAddresses
                .asSequence()
                .map { it.address }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                ?: return@mapNotNull null
            SelectedEndpoint(
                network = network,
                ipv4Address = ipv4Address,
                transports = transports,
                transportLabel = transportLabel(capabilities),
            )
        }
        val activeNetwork = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            manager.activeNetwork
        } else {
            @Suppress("DEPRECATION")
            manager.activeNetworkInfo?.type?.let { type ->
                allNetworks.firstOrNull { manager.getNetworkInfo(it)?.type == type }
            }
        }
        val candidates = endpoints.map { endpoint ->
            NsdEndpointCandidate(
                endpoint = endpoint,
                transports = endpoint.transports,
                isActiveNetwork = endpoint.network == activeNetwork,
            )
        }
        return retries.select(mode, transportOrder, candidates, SystemClock.elapsedRealtime())
    }

    private fun getAllNetworksCompat(manager: ConnectivityManager): List<Network> {
        val method = ConnectivityManager::class.java.getMethod("getAllNetworks")
        val networks = method.invoke(manager) as? Array<*> ?: return emptyList()
        return networks.filterIsInstance<Network>()
    }

    private fun transportLabel(capabilities: NetworkCapabilities): String {
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
    }

    private fun nsdTransports(capabilities: NetworkCapabilities): Set<NsdAdvertiseTransport> {
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return setOf(NsdAdvertiseTransport.VPN)
        }
        return buildSet {
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                add(NsdAdvertiseTransport.WIFI)
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                add(NsdAdvertiseTransport.CELLULAR)
            }
        }
    }

    companion object {
        private const val ESPHOME_SERVICE_TYPE = "_esphomelib._tcp.local"
        private const val DNS_SD_META_QUERY = "_services._dns-sd._udp.local"
        private const val MDNS_MULTICAST_IPV4 = "224.0.0.251"
        private const val MDNS_PORT = 5353
        private const val MDNS_PACKET_TTL = 255
        private const val RECORD_TTL_SECONDS = 120
        private const val INITIAL_ANNOUNCE_BURST_COUNT = 3
        private const val INITIAL_ANNOUNCE_BURST_INTERVAL_MS = 1_000L
        private const val PERIODIC_ANNOUNCE_INTERVAL_MS = 30_000L
        private const val NETWORK_RESELECT_DEBOUNCE_MS = 500L

        private const val DNS_FLAGS_RESPONSE_AUTHORITATIVE = 0x8400
        private const val DNS_CLASS_IN = 0x0001
        private const val DNS_CLASS_CACHE_FLUSH = 0x8000
        private const val DNS_TYPE_A = 1
        private const val DNS_TYPE_PTR = 12
        private const val DNS_TYPE_TXT = 16
        private const val DNS_TYPE_SRV = 33
    }

    private data class SelectedEndpoint(
        val network: Network,
        val ipv4Address: Inet4Address,
        val transports: Set<NsdAdvertiseTransport>,
        val transportLabel: String,
    )

    private data class AdvertisementRegistration(
        val settings: ProxySettings,
        val macAddress: String,
        val port: Int,
    )

    private class DnsRecord(
        val name: String,
        val type: Int,
        val klass: Int,
        val ttl: Int,
        val rdata: ByteArray,
    )

}

internal fun buildEspHomeMdnsTxtAttributes(
    macAddress: String,
    network: String,
    encryptionEnabled: Boolean,
): LinkedHashMap<String, String> = linkedMapOf(
    "version" to EspHomeCompatibility.VERSION,
    "mac" to macAddress,
    "platform" to "ESP32",
    "board" to "android",
    "network" to network,
).apply {
    if (encryptionEnabled) put("api_encryption", EspHomeCompatibility.NOISE_PROTOCOL_NAME)
}
