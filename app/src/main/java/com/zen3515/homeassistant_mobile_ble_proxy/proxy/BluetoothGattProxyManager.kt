package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.Manifest
import android.content.BroadcastReceiver
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresPermission
import androidx.core.content.getSystemService
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.ArrayDeque
import java.util.UUID

class BluetoothGattProxyManager internal constructor(
    private val context: Context,
    private val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    private val onEvent: (Event) -> Unit,
    private val onError: (String) -> Unit,
    private val onInfo: (String) -> Unit = {},
    private val connectionParamsController: BluetoothConnectionParamsController =
        UnsupportedBluetoothConnectionParamsController,
    private val lastSeenDevice: (String) -> BluetoothDevice? = { null },
    private val onPauseScanning: (() -> BluetoothScanPauseToken)? = null,
    private val onResumeScanning: (BluetoothScanPauseToken) -> Boolean = { false },
) {
    sealed interface Event {
        data class DeviceLinkConnected(
            val address: Long,
        ) : Event

        data class DeviceConnection(
            val address: Long,
            val connected: Boolean,
            val mtu: Int,
            val error: Int,
            val recipients: Set<GattClient>,
            val linkReleased: Boolean = !connected,
        ) : Event

        data class DevicePairing(
            val address: Long,
            val paired: Boolean,
            val error: Int,
            val client: GattClient,
        ) : Event

        data class DeviceUnpairing(
            val address: Long,
            val success: Boolean,
            val error: Int,
            val client: GattClient,
        ) : Event

        data class DeviceClearCache(
            val address: Long,
            val success: Boolean,
            val error: Int,
            val client: GattClient,
        ) : Event

        data class ConnectionsChanged(
            val free: Int,
            val limit: Int,
            val allocated: List<Long>,
        ) : Event

        data class GattServicesComplete(
            val address: Long,
            val services: List<EspHomeProtoCodec.GattService>,
            val recipients: Set<GattClient>,
        ) : Event

        class GattRead(
            val address: Long,
            val handle: Int,
            val data: ByteArray,
            val client: GattClient,
        ) : Event

        data class GattWrite(
            val address: Long,
            val handle: Int,
            val client: GattClient,
        ) : Event

        data class GattNotify(
            val address: Long,
            val handle: Int,
            val client: GattClient,
        ) : Event

        class GattNotifyData(
            val address: Long,
            val handle: Int,
            val data: ByteArray,
            val recipients: Set<GattClient>,
        ) : Event

        data class GattError(
            val address: Long,
            val handle: Int,
            val error: Int,
            val client: GattClient,
        ) : Event
    }

    private enum class ConnectionState {
        CONNECTING,
        CONNECTED,
        DISCONNECTING,
    }

    private enum class BondAction {
        PAIR,
        UNPAIR,
    }

    private class BondRequest(val action: BondAction, val client: GattClient)

    private class ClearCacheSession(
        val client: GattClient,
        val gatt: BluetoothGatt,
        var timeout: Runnable? = null,
    )

    private sealed interface PendingOperation {
        val client: GattClient? get() = null
        val replyTo: GattClient? get() = client
        val errorHandle: Int

        data object DiscoverServices : PendingOperation {
            override val errorHandle: Int = 0
        }

        data class ReadCharacteristic(
            val handle: Int,
            val characteristic: BluetoothGattCharacteristic,
            override val client: GattClient,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        data class ReadDescriptor(
            val handle: Int,
            val descriptor: BluetoothGattDescriptor,
            override val client: GattClient,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        class WriteCharacteristic(
            val handle: Int,
            val characteristic: BluetoothGattCharacteristic,
            val data: ByteArray,
            val withResponse: Boolean,
            override val client: GattClient,
        ) : PendingOperation {
            // Clients match replies by address and handle. A reply to a command can
            // complete the next request. Keep the owner until Android calls back.
            override val replyTo: GattClient? get() = client.takeIf { withResponse }
            override val errorHandle: Int = handle
        }

        class WriteDescriptor(
            val handle: Int,
            val descriptor: BluetoothGattDescriptor,
            val data: ByteArray,
            override val client: GattClient,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        class NotifyHandle(
            val handle: Int,
            val enable: Boolean,
            override val client: GattClient,
        ) : PendingOperation {
            override val errorHandle: Int = handle
            var descriptor: BluetoothGattDescriptor? = null
        }
    }

    private class Connection(
        val address: Long,
        val macAddress: String,
        val gatt: BluetoothGatt,
        val serviceCachePolicy: GattServiceCachePolicy,
        var state: ConnectionState,
        var mtu: Int,
        val disconnectWatchdog: DisconnectWatchdog,
        val operation: GattOperationSlot<PendingOperation>,
        var lastOfferedHandleTable: GattHandleTable?,
    ) {
        val readyGate = GattConnectionReadyGate(serviceCachePolicy)
        var connectTimeout: Runnable? = null
        var mtuNegotiationPending: Boolean = false
        var mtuNegotiationTimeout: Runnable? = null
        var servicesLoaded: Boolean = false
        var handleTable: GattHandleTable? = null
        var handlesVerified: Boolean = false
        var serviceRefreshRequired: Boolean = false
        var rediscoverServicesWhenIdle: Boolean = false
        var discardNextServiceDiscoveryResult: Boolean = false
        var pendingServiceDiscoveryReason: String? = null
        val requests = GattRequests()
        var pairingClient: GattClient? = null
        val services: MutableList<EspHomeProtoCodec.GattService> = mutableListOf()
        val characteristicsByHandle: MutableMap<Int, BluetoothGattCharacteristic> = mutableMapOf()
        val characteristicHandlesByCharacteristic: MutableMap<BluetoothGattCharacteristic, Int> = mutableMapOf()
        val descriptorsByHandle: MutableMap<Int, BluetoothGattDescriptor> = mutableMapOf()

        val pendingOperations: ArrayDeque<PendingOperation> = ArrayDeque()
        val teardownGuard = ConnectionTeardownGuard()
    }

    private val bluetoothManager: BluetoothManager? = context.getSystemService<BluetoothManager>()
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var stopped = false
    private val pendingConnects = PendingGattConnects(mainHandler::postDelayed, mainHandler::removeCallbacks)
    private val connectRetries = GattConnectRetryPolicy()
    private val scanPause = ConnectScanPause(onPauseScanning, onResumeScanning, onLog = ::logInfo)
    private val connections = linkedMapOf<Long, Connection>()
    private val linkOwners = GattLinkOwners()
    private val offeredHandleTables = linkedMapOf<Long, GattHandleTable>()
    private val pendingBondActions = mutableMapOf<Long, BondRequest>()
    private val pendingBondTimeouts = mutableMapOf<Long, Runnable>()
    private val pendingClearCacheSessions = mutableMapOf<Long, ClearCacheSession>()
    private var bondReceiverRegistered = false

    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                return
            }

            val device: BluetoothDevice = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            val mac = device.address ?: return
            val address = ProxyIdentity.macToLong(mac)
            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            val previousBondState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE)

            runOnMain {
                onBondStateChanged(address, bondState, previousBondState)
            }
        }
    }

    @Volatile
    private var allocatedSnapshot: List<Long> = emptyList()

    fun connectionLimit(): Int = maxConnections

    fun allocatedConnections(): List<Long> = allocatedSnapshot

    fun supportsExactConnectionParameters(): Boolean = connectionParamsController.supportsExactParameters

    fun handleSetConnectionParams(
        request: EspHomeProtoCodec.ConnectionParamsRequest,
        onResult: (Int) -> Unit,
    ) {
        runOnMain {
            if (!connectionParamsController.supportsExactParameters) {
                onResult(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
                return@runOnMain
            }
            val connection = connections[request.address]
            if (connection == null || connection.state != ConnectionState.CONNECTED) {
                onResult(ERROR_NOT_CONNECTED)
                return@runOnMain
            }

            val normalizedRequest = request.clampedToBleParameterWidth()
            val error = try {
                connectionParamsController.apply(connection.gatt, normalizedRequest)
            } catch (securityException: SecurityException) {
                onError(
                    "Connection parameter permission denied for ${connection.macAddress}: " +
                        securityException.message,
                )
                ERROR_PERMISSION_DENIED
            } catch (throwable: Throwable) {
                onError(
                    "Connection parameter update failed for ${connection.macAddress}: " +
                        throwable.message,
                )
                ERROR_OPERATION_FAILED
            }
            onResult(error)
        }
    }

    fun releaseClient(client: GattClient, disconnected: Boolean) {
        runOnMain {
            if (stopped) return@runOnMain
            connections.values.forEach { it.detach(client) }
            // Android may still complete the bond. A replacement client can
            // wait for that broadcast without inheriting the old request.
            pendingBondActions.filterValues { it.client === client }.keys.forEach { address ->
                pendingBondActions.remove(address)
                clearBondTimeout(address)
            }
            pendingClearCacheSessions.filterValues { it.client === client }.keys.forEach { address ->
                finishClearCacheSession(address, error = null)
            }
            linkOwners.release(client, disconnected).forEach(::disconnectDevice)
        }
    }

    fun handleDeviceRequest(request: EspHomeProtoCodec.DeviceRequest, client: GattClient) {
        runOnMain {
            if (stopped || client.disconnected) return@runOnMain
            val policy = when (request.requestType) {
                EspHomeProtoCodec.BluetoothDeviceRequestType.CONNECT -> GattServiceCachePolicy.LEGACY
                EspHomeProtoCodec.BluetoothDeviceRequestType.CONNECT_V3_WITH_CACHE -> GattServiceCachePolicy.PREFER_PLATFORM_CACHE
                EspHomeProtoCodec.BluetoothDeviceRequestType.CONNECT_V3_WITHOUT_CACHE,
                -> GattServiceCachePolicy.FORCE_DISCOVERY
                EspHomeProtoCodec.BluetoothDeviceRequestType.DISCONNECT ->
                    return@runOnMain requestDisconnect(request.address, client)
                EspHomeProtoCodec.BluetoothDeviceRequestType.PAIR -> return@runOnMain handlePairRequest(request.address, client)
                EspHomeProtoCodec.BluetoothDeviceRequestType.UNPAIR -> return@runOnMain handleUnpairRequest(request.address, client)
                EspHomeProtoCodec.BluetoothDeviceRequestType.CLEAR_CACHE -> return@runOnMain handleClearCacheRequest(request.address, client)
            }
            connectDevice(request.address, policy, client)
        }
    }

    private fun reportGattError(address: Long, handle: Int, error: Int, replyTo: GattClient?) {
        if (replyTo != null) {
            emit(Event.GattError(address, handle, error, replyTo))
        } else {
            logInfo("GATT write without response failed for handle $handle: error=$error")
        }
    }

    private fun connectionForRequest(
        address: Long,
        handle: Int,
        client: GattClient,
        replyTo: GattClient? = client,
    ): Connection? {
        if (stopped || client.disconnected) return null
        val connection = connections[address]
        if (connection?.state != ConnectionState.CONNECTED || !linkOwners.owns(address, client)) {
            reportGattError(address, handle, ERROR_NOT_CONNECTED, replyTo)
            return null
        }
        return connection
    }

    fun handleGetServices(address: Long, client: GattClient) {
        runOnMain {
            val connection = connectionForRequest(address, 0, client) ?: return@runOnMain
            connection.requests.requestServices(client)
            val loaded = connection.servicesLoaded ||
                (!connection.serviceRefreshRequired && connection.serviceCachePolicy.allowsPlatformCache &&
                    tryPopulateServiceCacheFromPlatform(connection, "get_services request"))
            if (connection.serviceRefreshRequired || !loaded) {
                requestServiceDiscovery(connection, "get_services request")
            } else if (!connection.mtuNegotiationPending) {
                emitServices(connection)
            }
        }
    }

    fun handleRead(request: EspHomeProtoCodec.AddressHandle, client: GattClient) {
        runOnMain {
            val connection = connectionForRequest(request.address, request.handle, client) ?: return@runOnMain

            if (!ensureServiceCache(connection, request.handle, client)) {
                return@runOnMain
            }
            val characteristic = connection.characteristicsByHandle[request.handle]
            if (characteristic == null) {
                emit(Event.GattError(request.address, request.handle, ERROR_INVALID_HANDLE, client))
                return@runOnMain
            }

            enqueueOperation(connection, PendingOperation.ReadCharacteristic(request.handle, characteristic, client))
        }
    }

    fun handleWrite(request: EspHomeProtoCodec.GattWriteRequest, client: GattClient) {
        runOnMain {
            val replyTo = client.takeIf { request.response }
            val connection = connectionForRequest(request.address, request.handle, client, replyTo) ?: return@runOnMain

            if (!ensureServiceCache(connection, request.handle, replyTo)) {
                return@runOnMain
            }
            val characteristic = connection.characteristicsByHandle[request.handle]
            if (characteristic == null) {
                reportGattError(request.address, request.handle, ERROR_INVALID_HANDLE, replyTo)
                return@runOnMain
            }

            enqueueOperation(
                connection,
                PendingOperation.WriteCharacteristic(
                    client = client,
                    handle = request.handle,
                    characteristic = characteristic,
                    data = request.data,
                    withResponse = request.response,
                ),
            )
        }
    }

    fun handleReadDescriptor(request: EspHomeProtoCodec.AddressHandle, client: GattClient) {
        runOnMain {
            val connection = connectionForRequest(request.address, request.handle, client) ?: return@runOnMain

            if (!ensureServiceCache(connection, request.handle, client)) {
                return@runOnMain
            }
            val descriptor = connection.descriptorsByHandle[request.handle]
            if (descriptor == null) {
                emit(Event.GattError(request.address, request.handle, ERROR_INVALID_HANDLE, client))
                return@runOnMain
            }

            enqueueOperation(connection, PendingOperation.ReadDescriptor(request.handle, descriptor, client))
        }
    }

    fun handleWriteDescriptor(request: EspHomeProtoCodec.GattWriteDescriptorRequest, client: GattClient) {
        runOnMain {
            val connection = connectionForRequest(request.address, request.handle, client) ?: return@runOnMain

            if (!ensureServiceCache(connection, request.handle, client)) {
                return@runOnMain
            }
            val descriptor = connection.descriptorsByHandle[request.handle]
            if (descriptor == null) {
                emit(Event.GattError(request.address, request.handle, ERROR_INVALID_HANDLE, client))
                return@runOnMain
            }

            enqueueOperation(
                connection,
                PendingOperation.WriteDescriptor(
                    client = client,
                    handle = request.handle,
                    descriptor = descriptor,
                    data = request.data,
                ),
            )
        }
    }

    fun handleNotify(request: EspHomeProtoCodec.GattNotifyRequest, client: GattClient) {
        runOnMain {
            val connection = connectionForRequest(request.address, request.handle, client) ?: return@runOnMain

            enqueueOperation(
                connection,
                PendingOperation.NotifyHandle(
                    client = client,
                    handle = request.handle,
                    enable = request.enable,
                ),
            )
        }
    }

    fun createBondIfUnbonded(address: Long) {
        runOnMain {
            val connection = connections[address] ?: return@runOnMain
            if (!stopped && connection.state == ConnectionState.CONNECTED) createBondIfUnbonded(connection)
        }
    }

    private fun createBondIfUnbonded(connection: Connection): Boolean {
        val device = connection.gatt.device
        if (!hasConnectPermission()) {
            logInfo("GATT auto-pair skipped for ${connection.macAddress}: missing BLUETOOTH_CONNECT permission")
            return false
        }

        val bondState = try {
            device.bondState
        } catch (securityException: SecurityException) {
            logInfo("GATT auto-pair permission denied for ${connection.macAddress}: ${securityException.message}")
            return false
        }

        if (bondState == BluetoothDevice.BOND_NONE) {
            logInfo("GATT auto-pair triggering createBond() for ${connection.macAddress}")
            return try {
                device.createBond()
            } catch (securityException: SecurityException) {
                logInfo("GATT auto-pair createBond() permission denied for ${connection.macAddress}: ${securityException.message}")
                false
            }
        }
        logInfo("GATT auto-pair skipped for ${connection.macAddress}: already bonded ($bondState)")
        return true
    }

    private fun handlePairRequest(address: Long, client: GattClient) {
        if (address in pendingBondActions || connections[address]?.pairingClient != null) {
            emit(Event.DevicePairing(address, paired = false, error = ERROR_BUSY, client = client))
            return
        }
        val localAdapter = enabledAdapterOrFail { error ->
            emit(Event.DevicePairing(client = client, address = address, paired = false, error = error))
            return
        }

        val device = resolveDevice(localAdapter, address) ?: run {
            emit(Event.DevicePairing(client = client, address = address, paired = false, error = ERROR_INVALID_HANDLE))
            return
        }

        val bondState = try {
            device.bondState
        } catch (securityException: SecurityException) {
            emit(Event.DevicePairing(client = client, address = address, paired = false, error = ERROR_PERMISSION_DENIED))
            onError("Pair request permission denied for ${device.address}: ${securityException.message}")
            return
        }

        if (bondState == BluetoothDevice.BOND_BONDED) {
            connections[address]?.takeIf { it.state == ConnectionState.CONNECTED }?.let { connection ->
                logInfo("GATT pair request for ${connection.macAddress}: already bonded, responding without rediscovery")
            }
            emit(Event.DevicePairing(client = client, address = address, paired = true, error = 0))
            return
        }

        if (!registerBondReceiverIfNeeded()) {
            emit(Event.DevicePairing(client = client, address = address, paired = false, error = ERROR_OPERATION_FAILED))
            return
        }
        startBondRequest(address, BondRequest(BondAction.PAIR, client))

        if (bondState == BluetoothDevice.BOND_BONDING) {
            return
        }

        val started = try {
            device.createBond()
        } catch (securityException: SecurityException) {
            emit(Event.DevicePairing(client = client, address = address, paired = false, error = ERROR_PERMISSION_DENIED))
            pendingBondActions.remove(address)
            clearBondTimeout(address)
            onError("Pair request permission denied for ${device.address}: ${securityException.message}")
            return
        } catch (throwable: Throwable) {
            onError("Pair request failed to start for ${device.address}: ${throwable.message}")
            false
        }

        if (!started) {
            pendingBondActions.remove(address)
            clearBondTimeout(address)
            emit(Event.DevicePairing(client = client, address = address, paired = false, error = ERROR_OPERATION_FAILED))
        }
    }

    private fun handleUnpairRequest(address: Long, client: GattClient) {
        if (address in pendingBondActions || connections[address]?.pairingClient != null) {
            emit(Event.DeviceUnpairing(address, success = false, error = ERROR_BUSY, client = client))
            return
        }
        val localAdapter = enabledAdapterOrFail { error ->
            emit(Event.DeviceUnpairing(client = client, address = address, success = false, error = error))
            return
        }

        val device = resolveDevice(localAdapter, address) ?: run {
            emit(Event.DeviceUnpairing(client = client, address = address, success = false, error = ERROR_INVALID_HANDLE))
            return
        }

        val bondState = try {
            device.bondState
        } catch (securityException: SecurityException) {
            emit(Event.DeviceUnpairing(client = client, address = address, success = false, error = ERROR_PERMISSION_DENIED))
            onError("Unpair request permission denied for ${device.address}: ${securityException.message}")
            return
        }

        if (bondState == BluetoothDevice.BOND_NONE) {
            emit(Event.DeviceUnpairing(client = client, address = address, success = true, error = 0))
            return
        }

        if (!registerBondReceiverIfNeeded()) {
            emit(Event.DeviceUnpairing(client = client, address = address, success = false, error = ERROR_OPERATION_FAILED))
            return
        }
        startBondRequest(address, BondRequest(BondAction.UNPAIR, client))

        val started = runCatching {
            val removeBond = device.javaClass.getMethod("removeBond")
            removeBond.invoke(device) as? Boolean ?: false
        }.getOrElse {
            onError("Unpair request failed to start for ${device.address}: ${it.message}")
            false
        }

        if (!started) {
            pendingBondActions.remove(address)
            clearBondTimeout(address)
            emit(Event.DeviceUnpairing(client = client, address = address, success = false, error = ERROR_OPERATION_FAILED))
        }
    }

    private fun handleClearCacheRequest(address: Long, client: GattClient) {
        val localAdapter = enabledAdapterOrFail { error ->
            emit(Event.DeviceClearCache(client = client, address = address, success = false, error = error))
            return
        }

        val existing = connections[address]
        if (existing != null) {
            if (!linkOwners.owns(address, client) || existing.state != ConnectionState.CONNECTED ||
                existing.operation.current != null || existing.mtuNegotiationPending
            ) {
                emit(Event.DeviceClearCache(address, false, ERROR_BUSY, client))
                return
            }
            val refreshed = invokeRefresh(existing.gatt)
            emit(
                Event.DeviceClearCache(
                    client = client,
                    address = address,
                    success = refreshed,
                    error = if (refreshed) 0 else ERROR_OPERATION_FAILED,
                )
            )
            return
        }

        if (address in pendingConnects.addresses || address in pendingClearCacheSessions) {
            emit(Event.DeviceClearCache(address, false, ERROR_BUSY, client))
            return
        }
        if (allocatedSnapshot.size >= maxConnections) {
            emit(Event.DeviceClearCache(address, false, ERROR_NO_RESOURCES, client))
            return
        }

        val device = resolveDevice(localAdapter, address) ?: run {
            emit(Event.DeviceClearCache(client = client, address = address, success = false, error = ERROR_INVALID_HANDLE))
            return
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                runOnMain {
                    val session = pendingClearCacheSessions[address]
                    if (session == null || session.gatt != gatt) {
                        closeGattQuietly(gatt, "orphan clear-cache callback")
                        return@runOnMain
                    }

                    // Refresh is the only operation on this temporary link. Release
                    // it before replying so a reconnect cannot race its teardown.
                    when {
                        status != BluetoothGatt.GATT_SUCCESS -> finishClearCacheSession(address, status)
                        newState == BluetoothProfile.STATE_CONNECTED -> {
                            val error = if (invokeRefresh(gatt)) 0 else ERROR_OPERATION_FAILED
                            finishClearCacheSession(address, error)
                        }
                        newState == BluetoothProfile.STATE_DISCONNECTED ->
                            finishClearCacheSession(address, ERROR_OPERATION_FAILED)
                    }
                }
            }
        }

        val gatt = try {
            device.connectGattCompat(callback)
        } catch (securityException: SecurityException) {
            emit(Event.DeviceClearCache(client = client, address = address, success = false, error = ERROR_PERMISSION_DENIED))
            onError("Clear cache connection permission denied for ${device.address}: ${securityException.message}")
            return
        } catch (throwable: Throwable) {
            onError("Clear cache connection failed for ${device.address}: ${throwable.message}")
            null
        }

        if (gatt == null) {
            emit(Event.DeviceClearCache(client = client, address = address, success = false, error = ERROR_OPERATION_FAILED))
            return
        }

        val session = ClearCacheSession(client, gatt)
        val timeout = Runnable {
            runOnMain {
                if (pendingClearCacheSessions[address] !== session) return@runOnMain
                finishClearCacheSession(address, ERROR_OPERATION_FAILED)
            }
        }
        session.timeout = timeout
        pendingClearCacheSessions[address] = session
        publishAllocationIfChanged()
        mainHandler.postDelayed(timeout, CLEAR_CACHE_TIMEOUT_MS)
    }

    /** Android may drop links without a disconnect callback when Bluetooth is turned off. */
    internal fun onBluetoothDisabled() {
        runOnMain {
            if (stopped) return@runOnMain
            pendingConnects.addresses.toList().forEach { address ->
                pendingConnects.cancel(address)
                emitDisconnected(address, ERROR_NOT_CONNECTED)
                releasePendingConnect(address)
            }
            connections.values.toList().forEach { closeConnection(it, ERROR_NOT_CONNECTED) }
            pendingClearCacheSessions.keys.toList().forEach { finishClearCacheSession(it, ERROR_NOT_CONNECTED) }
            pendingBondActions.keys.toList().forEach { failPendingBond(it, ERROR_NOT_CONNECTED) }
        }
    }

    fun stop() {
        stopped = true
        runOnMain {
            allocatedSnapshot.forEach(connectRetries::reset)
            pendingConnects.cancelAll()
            // The server is closed, so returning the token cannot restart its scanner.
            scanPause.resumeIfNoneConnecting(anyConnecting = false)
            val existing = connections.values.toList()
            connections.clear()
            offeredHandleTables.clear()
            existing.forEach { connection ->
                cancelConnectionTimeouts(connection)
                disconnectGattQuietly(connection.gatt, connection.macAddress)
                closeGattQuietly(connection.gatt, connection.macAddress)
            }

            pendingBondActions.clear()
            pendingBondTimeouts.values.forEach(mainHandler::removeCallbacks)
            pendingBondTimeouts.clear()

            val cacheSessions = pendingClearCacheSessions.values.toList()
            pendingClearCacheSessions.clear()
            updateAllocatedSnapshot()
            cacheSessions.forEach { session ->
                session.timeout?.let(mainHandler::removeCallbacks)
                disconnectGattQuietly(session.gatt, "clear-cache")
                closeGattQuietly(session.gatt, "clear-cache")
            }

            unregisterBondReceiverIfNeeded()

            emitConnectionsChanged()
        }
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun emit(event: Event) {
        onEvent(event)
    }

    private fun logInfo(message: String) {
        onInfo(message)
    }

    private fun emitConnectionsChanged() {
        val allocated = allocatedSnapshot
        emit(
            Event.ConnectionsChanged(
                free = (maxConnections - allocated.size).coerceAtLeast(0),
                limit = maxConnections,
                allocated = allocated,
            )
        )
    }

    private fun updateAllocatedSnapshot() {
        allocatedSnapshot = connections.keys.toList() + pendingConnects.addresses + pendingClearCacheSessions.keys
        linkOwners.retainAllocated(allocatedSnapshot)
    }

    private fun publishAllocationIfChanged() {
        val previous = allocatedSnapshot
        updateAllocatedSnapshot()
        if (previous != allocatedSnapshot) emitConnectionsChanged()
    }

    private fun ensureServiceCache(connection: Connection, requestHandle: Int, replyTo: GattClient?): Boolean {
        if (connection.servicesLoaded && !connection.serviceRefreshRequired) {
            return verifyHandleLayout(connection, requestHandle, replyTo)
        }

        if (connection.serviceRefreshRequired) {
            reportGattError(connection.address, requestHandle, ERROR_BUSY, replyTo)
            logInfo("GATT operation waiting for post-pair service refresh on ${connection.macAddress}")
            return false
        }

        if (connection.serviceCachePolicy.allowsPlatformCache &&
            tryPopulateServiceCacheFromPlatform(connection, "platform cache")
        ) {
            return verifyHandleLayout(connection, requestHandle, replyTo)
        }

        reportGattError(connection.address, requestHandle, ERROR_INVALID_HANDLE, replyTo)
        return false
    }

    private fun canUseHandleLayout(connection: Connection): Boolean =
        connection.serviceCachePolicy == GattServiceCachePolicy.LEGACY ||
            (connection.readyGate.isReady && connection.handlesVerified)

    private fun verifyHandleLayout(connection: Connection, handle: Int, replyTo: GattClient?): Boolean {
        if (canUseHandleLayout(connection)) {
            return true
        }
        logInfo("GATT handle $handle rejected for ${connection.macAddress}: request the current service table")
        reportGattError(connection.address, handle, ERROR_INVALID_HANDLE, replyTo)
        return false
    }

    private fun emitServices(connection: Connection) {
        val recipients = connection.requests.takeServiceRequesters()
        if (recipients.isEmpty()) return
        connection.handleTable?.let { table ->
            offeredHandleTables.remove(connection.address)
            offeredHandleTables[connection.address] = table
            if (offeredHandleTables.size > MAX_OFFERED_HANDLE_TABLES) {
                offeredHandleTables.remove(offeredHandleTables.keys.first())
            }
            connection.lastOfferedHandleTable = table
            connection.handlesVerified = true
        }
        emit(
            Event.GattServicesComplete(
                address = connection.address,
                services = connection.services.toList(),
                recipients = recipients,
            )
        )
    }

    private fun rejectBusyOperation(connection: Connection, operation: PendingOperation) {
        if (operation.client != null) {
            reportGattError(connection.address, operation.errorHandle, ERROR_BUSY, operation.replyTo)
        }
    }

    private fun enqueueOperation(connection: Connection, operation: PendingOperation) {
        if (connection.pendingOperations.size >= MAX_PENDING_OPERATIONS) {
            rejectBusyOperation(connection, operation)
            return
        }
        connection.pendingOperations.addLast(operation)
        pumpOperationQueue(connection)
    }

    private fun requestServiceDiscovery(connection: Connection, reason: String) {
        if (connection.state != ConnectionState.CONNECTED) {
            return
        }

        connection.pendingServiceDiscoveryReason = reason
        val cacheModeLabel = connection.serviceCachePolicy.logLabel
        val mtuGateLabel = if (connection.mtuNegotiationPending) "pending" else "open"
        val inFlight = connection.operation.current
        if (inFlight is PendingOperation.DiscoverServices) {
            if (connection.discardNextServiceDiscoveryResult) {
                connection.rediscoverServicesWhenIdle = true
            }
            logInfo(
                "GATT service discovery already in progress for ${connection.macAddress}; " +
                    "reusing it for reason=$reason, cache_mode=$cacheModeLabel, mtu_gate=$mtuGateLabel",
            )
            return
        }

        if (connection.pendingOperations.any { it is PendingOperation.DiscoverServices }) {
            logInfo(
                "GATT service discovery already queued for ${connection.macAddress}; " +
                    "reusing it for reason=$reason, cache_mode=$cacheModeLabel, mtu_gate=$mtuGateLabel",
            )
            return
        }

        connection.pendingOperations.addFirst(PendingOperation.DiscoverServices)
        logInfo(
            "GATT service discovery queued for ${connection.macAddress}: " +
                "reason=$reason, cache_mode=$cacheModeLabel, mtu_gate=$mtuGateLabel",
        )
        pumpOperationQueue(connection)
    }

    private fun pumpOperationQueue(connection: Connection) {
        if (connection.state != ConnectionState.CONNECTED || connection.operation.current != null) {
            return
        }

        if (connection.mtuNegotiationPending) {
            return
        }

        val operation = if (connection.pendingOperations.isEmpty()) {
            null
        } else {
            connection.pendingOperations.removeFirst()
        } ?: return
        connection.operation.begin(operation) {
            if (connections[connection.address] !== connection || connection.state != ConnectionState.CONNECTED) {
                return@begin
            }
            // Android cannot correlate a late result with a newer operation on the same handle.
            // Retire the stale link so the client can reconnect on a fresh BluetoothGatt.
            logInfo("GATT operation timed out for ${connection.macAddress}, handle=${operation.errorHandle}")
            closeConnection(connection, ERROR_OPERATION_FAILED)
        }

        if (!hasConnectPermission()) {
            failOperation(connection, operation.errorHandle, ERROR_PERMISSION_DENIED)
            return
        }

        val started = try {
            when (operation) {
                PendingOperation.DiscoverServices -> {
                    val discoveryReason = connection.pendingServiceDiscoveryReason ?: "unspecified"
                    connection.gatt.discoverServices().also { startedDiscovery ->
                        if (startedDiscovery) {
                            logInfo(
                                "GATT starting on-air service discovery for ${connection.macAddress}: " +
                                    "reason=$discoveryReason, cache_mode=${connection.serviceCachePolicy.logLabel}",
                            )
                            connection.pendingServiceDiscoveryReason = null
                        } else {
                            logInfo(
                                "GATT failed to start on-air service discovery for ${connection.macAddress}: " +
                                    "reason=$discoveryReason, cache_mode=${connection.serviceCachePolicy.logLabel}",
                            )
                        }
                    }
                }

                is PendingOperation.ReadCharacteristic -> connection.gatt.readCharacteristic(operation.characteristic)

                is PendingOperation.ReadDescriptor -> connection.gatt.readDescriptor(operation.descriptor)

                is PendingOperation.WriteCharacteristic -> {
                    val writeType = if (operation.withResponse) {
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    } else {
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    }
                    writeCharacteristicCompat(
                        gatt = connection.gatt,
                        characteristic = operation.characteristic,
                        data = operation.data,
                        writeType = writeType,
                    )
                }

                is PendingOperation.WriteDescriptor -> {
                    // V3 clients write the descriptor separately from local notification registration.
                    // One departing subscriber must not turn off the peripheral for another.
                    if (operation.descriptor.uuid == CLIENT_CHARACTERISTIC_CONFIG_UUID &&
                        operation.data.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
                    ) {
                        val handle = operation.descriptor.characteristic?.let { resolveCharacteristicHandle(connection, it) }
                        if (handle != null && connection.requests.hasOtherSubscriber(handle, operation.client)) {
                            emit(Event.GattWrite(connection.address, operation.handle, operation.client))
                            completeOperation(connection)
                            return
                        }
                    }
                    writeDescriptorCompat(
                        gatt = connection.gatt,
                        descriptor = operation.descriptor,
                        data = operation.data,
                    )
                }

                is PendingOperation.NotifyHandle -> {
                    val characteristic = resolveCharacteristicForQueuedNotify(connection, operation) ?: return
                    if (connection.requests.hasOtherSubscriber(operation.handle, operation.client)) {
                        // Local registration is shared. Keep it enabled for the other subscriber.
                        finishNotify(connection, operation)
                        return
                    }
                    val clientConfigDescriptor = characteristic.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG_UUID)
                    if (clientConfigDescriptor == null) {
                        failOperation(connection, operation.handle, ERROR_INVALID_HANDLE)
                        return
                    }

                    operation.descriptor = clientConfigDescriptor
                    logInfo(
                        "GATT notify request for ${connection.macAddress}: " +
                            "handle=${operation.handle}, uuid=${characteristic.uuid}, enable=${operation.enable}, " +
                            "properties=${describeCharacteristicProperties(characteristic.properties)}, cccd=${clientConfigDescriptor.uuid}",
                    )

                    val cccdValue = when {
                        operation.enable && characteristicSupportsIndication(characteristic) ->
                            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        operation.enable -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        else -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                    }
                    val notifyMode = when {
                        cccdValue.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) -> "indication"
                        operation.enable -> "notification"
                        else -> "disable"
                    }
                    logInfo(
                        "GATT ${if (operation.enable) "enable" else "disable"} notify start for ${connection.macAddress}: " +
                            "handle=${operation.handle}, uuid=${characteristic.uuid}, mode=$notifyMode",
                    )
                    val subscribed = connection.gatt.setCharacteristicNotification(
                        characteristic,
                        operation.enable,
                    )
                    if (!subscribed) {
                        logInfo("GATT setCharacteristicNotification returned false for ${connection.macAddress}: handle=${operation.handle}")
                        false
                    } else if (connection.serviceCachePolicy.clientWritesCccd) {
                        true
                    } else {
                        writeDescriptorCompat(
                            gatt = connection.gatt,
                            descriptor = clientConfigDescriptor,
                            data = cccdValue,
                        )
                    }
                }
            }
        } catch (securityException: SecurityException) {
            failOperation(connection, operation.errorHandle, ERROR_PERMISSION_DENIED)
            onError("GATT operation permission denied for ${connection.macAddress}: ${securityException.message}")
            return
        } catch (throwable: Throwable) {
            onError("GATT operation failed to start for ${connection.macAddress}: ${throwable.message}")
            false
        }

        if (!started) {
            failOperation(connection, operation.errorHandle, ERROR_OPERATION_FAILED)
            return
        }

        // WRITE_TYPE_NO_RESPONSE skips the peripheral's ATT response. Android still
        // reports local completion via onCharacteristicWrite before it accepts the next write.
        // V3 clients write the CCCD themselves after local notification registration.
        if (operation is PendingOperation.NotifyHandle && connection.serviceCachePolicy.clientWritesCccd) {
            finishNotify(connection, operation)
        }
    }

    private fun finishNotify(connection: Connection, operation: PendingOperation.NotifyHandle) {
        if (linkOwners.owns(connection.address, operation.client)) {
            connection.requests.setSubscribed(operation.handle, operation.client, operation.enable)
            emit(Event.GattNotify(connection.address, operation.handle, operation.client))
        }
        completeOperation(connection)
    }

    private fun completeOperation(connection: Connection) {
        connection.operation.finish()
        if (connection.rediscoverServicesWhenIdle && connection.pendingOperations.none { it is PendingOperation.DiscoverServices }) {
            connection.rediscoverServicesWhenIdle = false
            requestServiceDiscovery(connection, "post-bond rediscovery")
            return
        }
        pumpOperationQueue(connection)
    }

    private fun failOperation(connection: Connection, handle: Int, error: Int) {
        val failedOperation = connection.operation.current
        connection.operation.finish()
        if (failedOperation is PendingOperation.DiscoverServices) {
            connection.pairingClient?.let { client ->
                connection.pairingClient = null
                emit(Event.DevicePairing(connection.address, false, error, client))
            }
            if (!connection.readyGate.isReady) {
                logInfo("GATT setup discovery failed for ${connection.macAddress}: error=$error")
                closeConnection(connection, error)
                return
            }
            for (client in connection.requests.takeServiceRequesters()) {
                emit(Event.GattError(connection.address, 0, error, client))
            }
            // These requests were queued behind discovery. Replaying a notify with no
            // service table would immediately start the same failed discovery again.
            val pending = connection.pendingOperations.iterator()
            while (pending.hasNext()) {
                val operation = pending.next() as? PendingOperation.NotifyHandle ?: continue
                pending.remove()
                emit(Event.GattError(connection.address, operation.handle, error, operation.client))
            }
        } else {
            failedOperation?.let { reportGattError(connection.address, handle, error, it.replyTo) }
        }
        if (connection.rediscoverServicesWhenIdle && connection.pendingOperations.none { it is PendingOperation.DiscoverServices }) {
            connection.rediscoverServicesWhenIdle = false
            requestServiceDiscovery(connection, "post-bond rediscovery after discovery failure")
            return
        }
        pumpOperationQueue(connection)
    }

    private fun resolveCharacteristicForQueuedNotify(
        connection: Connection,
        operation: PendingOperation.NotifyHandle,
    ): BluetoothGattCharacteristic? {
        if (connection.serviceRefreshRequired) {
            failOperation(connection, operation.handle, ERROR_BUSY)
            return null
        }

        if (!connection.servicesLoaded) {
            if (connection.serviceCachePolicy.allowsPlatformCache &&
                tryPopulateServiceCacheFromPlatform(connection, "notify handle=${operation.handle}")
            ) {
                // Continue with the newly loaded cache.
            } else {
                connection.operation.finish()
                connection.pendingOperations.addFirst(operation)
                requestServiceDiscovery(connection, "notify handle=${operation.handle} cache miss")
                return null
            }
        }

        if (!canUseHandleLayout(connection)) {
            logInfo("GATT notify handle ${operation.handle} rejected for ${connection.macAddress}: request the current service table")
            failOperation(connection, operation.handle, ERROR_INVALID_HANDLE)
            return null
        }
        val characteristic = connection.characteristicsByHandle[operation.handle]
        if (characteristic == null) {
            failOperation(connection, operation.handle, ERROR_INVALID_HANDLE)
            return null
        }
        return characteristic
    }

    private fun connectDevice(address: Long, serviceCachePolicy: GattServiceCachePolicy, client: GattClient) {
        val existing = connections[address]
        if (existing?.state == ConnectionState.DISCONNECTING) {
            // Finish the previous claim before the new client can receive events for this address.
            closeConnection(existing, ERROR_OPERATION_FAILED)
        } else if (existing != null || address in pendingConnects.addresses) {
            linkOwners.claim(address, client)
            if (existing?.state == ConnectionState.CONNECTED && existing.readyGate.isReady) {
                emitConnectionReady(existing, setOf(client))
            }
            return
        }
        if (address in pendingClearCacheSessions) {
            emitDisconnected(address, ERROR_BUSY, setOf(client), linkReleased = false)
            return
        }
        if (allocatedSnapshot.size >= maxConnections) {
            emitDisconnected(address, ERROR_NO_RESOURCES, setOf(client), linkReleased = false)
            return
        }
        // The reservation and even a synchronous start failure belong to this requester.
        linkOwners.claim(address, client)
        if (scanPause.pauseBeforeConnect()) {
            startConnectionLater(ConnectScanPause.PAUSE_BEFORE_CONNECT_MS, address, serviceCachePolicy)
        } else {
            startConnection(address, serviceCachePolicy)
        }
    }

    private fun startConnectionLater(delayMs: Long, address: Long, serviceCachePolicy: GattServiceCachePolicy) {
        val scheduled = pendingConnects.schedule(address, delayMs) {
            startConnection(address, serviceCachePolicy)
        }
        if (scheduled) {
            publishAllocationIfChanged()
        } else {
            emitDisconnected(address, ERROR_OPERATION_FAILED)
            releasePendingConnect(address)
        }
    }

    private fun releasePendingConnect(address: Long) {
        connectRetries.reset(address)
        publishAllocationIfChanged()
        resumeScanIfNoneConnecting()
    }

    private fun startConnection(address: Long, serviceCachePolicy: GattServiceCachePolicy) {
        if (stopped) return
        fun fail(error: Int) {
            emitDisconnected(address, error)
            releasePendingConnect(address)
        }

        val localAdapter = enabledAdapterOrFail { return fail(it) }

        val macAddress = ProxyIdentity.longToMac(address)
        val cacheModeLabel = serviceCachePolicy.logLabel
        val device = runCatching { lastSeenDevice(macAddress) ?: localAdapter.getRemoteDevice(macAddress) }
            .getOrElse { return fail(ERROR_INVALID_HANDLE) }
        logInfo("GATT connect request for $macAddress: cache_mode=$cacheModeLabel")

        val callback = createGattCallback(address)
        val gatt = try {
            device.connectGattCompat(callback)
        } catch (securityException: SecurityException) {
            onError("Connection permission denied for $macAddress: ${securityException.message}")
            return fail(ERROR_PERMISSION_DENIED)
        } catch (throwable: Throwable) {
            onError("Failed to connect to $macAddress: ${throwable.message}")
            return fail(ERROR_OPERATION_FAILED)
        }

        if (gatt == null) return fail(ERROR_OPERATION_FAILED)

        connections[address] = Connection(
            address = address,
            macAddress = macAddress,
            gatt = gatt,
            serviceCachePolicy = serviceCachePolicy,
            state = ConnectionState.CONNECTING,
            mtu = DEFAULT_MTU,
            disconnectWatchdog = watchdog(DISCONNECT_TIMEOUT_MS),
            operation = GattOperationSlot(watchdog(OPERATION_TIMEOUT_MS)),
            lastOfferedHandleTable = offeredHandleTables[address],
        )
        scheduleConnectTimeout(connections.getValue(address))
        publishAllocationIfChanged()
    }

    private fun watchdog(timeoutMs: Long) = DisconnectWatchdog(
        timeoutMs = timeoutMs,
        postDelayed = { callback, delayMs -> mainHandler.postDelayed(callback, delayMs) },
        removeCallback = mainHandler::removeCallbacks,
    )

    private fun Connection.detach(client: GattClient) {
        if (pairingClient === client) pairingClient = null
        if (operation.current?.client === client) operation.detach()
        requests.detach(client)
        pendingOperations.removeAll { it.client === client }
    }

    private fun requestDisconnect(address: Long, client: GattClient) {
        connections[address]?.detach(client)
        if (linkOwners.requestDisconnect(address, client)) {
            disconnectDevice(address)
        } else {
            // A shared link stays up. Acknowledge only this session, including repeated requests.
            val error = if (address in allocatedSnapshot) 0 else ERROR_NOT_CONNECTED
            emitDisconnected(address, error, setOf(client), linkReleased = false)
        }
    }

    private fun disconnectDevice(address: Long) {
        if (pendingConnects.cancel(address)) {
            emitDisconnected(address, 0)
            releasePendingConnect(address)
            return
        }
        val connection = connections[address]
        if (connection == null) {
            emitDisconnected(address, ERROR_NOT_CONNECTED)
            return
        }
        if (!hasConnectPermission()) {
            closeConnection(connection, ERROR_PERMISSION_DENIED)
            return
        }

        if (connection.state == ConnectionState.DISCONNECTING) {
            if (!connection.disconnectWatchdog.isArmed) {
                scheduleDisconnectTimeout(connection)
            }
            logInfo("GATT disconnect already pending for ${connection.macAddress}")
            return
        }

        connection.state = ConnectionState.DISCONNECTING
        cancelConnectionTimeouts(connection)
        val disconnected = runCatching {
            disconnectGattQuietly(connection.gatt, connection.macAddress)
        }.getOrElse {
            onError("Failed to disconnect ${connection.macAddress}: ${it.message}")
            false
        }
        if (!disconnected) {
            closeConnection(connection, ERROR_OPERATION_FAILED)
            return
        }
        scheduleDisconnectTimeout(connection)
    }

    private fun closeConnection(connection: Connection, error: Int) {
        if (connections[connection.address] !== connection || !connection.teardownGuard.tryFinalize()) {
            closeGattQuietly(connection.gatt, "stale ${connection.macAddress}")
            return
        }
        val recipients = linkOwners.recipients(connection.address)
        connections.remove(connection.address)
        connectRetries.reset(connection.address)
        updateAllocatedSnapshot()

        cancelConnectionTimeouts(connection)
        closeGattQuietly(connection.gatt, connection.macAddress)

        connection.pendingOperations.clear()

        connection.pairingClient?.let { client ->
            // Even a clean disconnect interrupted the authenticated service lookup.
            val pairingError = if (error == 0) ERROR_OPERATION_FAILED else error
            emit(Event.DevicePairing(connection.address, false, pairingError, client))
        }

        emitDisconnected(connection.address, error, recipients)
        emitConnectionsChanged()
        resumeScanIfNoneConnecting()
    }

    private fun cancelConnectionTimeouts(connection: Connection) {
        cancelConnectTimeout(connection)
        connection.disconnectWatchdog.cancel()
        connection.operation.finish()
        connection.mtuNegotiationTimeout?.let(mainHandler::removeCallbacks)
        connection.mtuNegotiationTimeout = null
        connection.mtuNegotiationPending = false
    }

    private fun clearServiceCache(connection: Connection) {
        connection.servicesLoaded = false
        connection.handleTable = null
        connection.handlesVerified = false
        connection.services.clear()
        connection.characteristicsByHandle.clear()
        connection.characteristicHandlesByCharacteristic.clear()
        connection.descriptorsByHandle.clear()
    }

    private fun tryPopulateServiceCacheFromPlatform(connection: Connection, source: String): Boolean {
        val services = getGattServicesOrNull(connection) ?: return false
        if (services.isEmpty()) {
            return false
        }

        if (!rebuildServiceCache(connection, services)) {
            return false
        }
        connection.servicesLoaded = true
        connection.serviceRefreshRequired = false
        logInfo(
            "GATT loaded services from platform cache for ${connection.macAddress}: " +
                "reason=$source, cache_mode=${connection.serviceCachePolicy.logLabel}",
        )
        logDiscoveredServices(connection, services, source)
        return true
    }

    private fun preparePostBondServiceRefresh(connection: Connection) {
        val queuedCount = connection.pendingOperations.size
        if (queuedCount > 0) {
            for (operation in connection.pendingOperations) {
                rejectBusyOperation(connection, operation)
            }
            connection.pendingOperations.clear()
            logInfo("GATT dropped $queuedCount queued operation(s) for ${connection.macAddress} after bond completion")
        }

        connection.serviceRefreshRequired = true
        connection.discardNextServiceDiscoveryResult = false
        clearServiceCache(connection)

        if (connection.operation.current is PendingOperation.DiscoverServices) {
            connection.discardNextServiceDiscoveryResult = true
            connection.rediscoverServicesWhenIdle = true
            logInfo("GATT bond completed for ${connection.macAddress}; waiting for in-flight discovery to finish before authenticated rediscovery")
            return
        }

        logInfo("GATT bond completed for ${connection.macAddress}; requesting authenticated service rediscovery")
        requestServiceDiscovery(connection, "bond completed")
    }

    private fun beginInitialMtuNegotiation(connection: Connection) {
        connection.mtuNegotiationTimeout?.let(mainHandler::removeCallbacks)
        connection.mtuNegotiationPending = true
        val timeout = Runnable {
            runOnMain {
                val current = connections[connection.address] ?: return@runOnMain
                if (current !== connection || !connection.mtuNegotiationPending) {
                    return@runOnMain
                }
                logInfo(
                    "GATT initial MTU negotiation timed out for ${connection.macAddress}; " +
                        "continuing with mtu=${connection.mtu}",
                )
                completeInitialMtuNegotiation(connection, "timeout")
            }
        }
        connection.mtuNegotiationTimeout = timeout
        mainHandler.postDelayed(timeout, INITIAL_MTU_TIMEOUT_MS)
    }

    private fun cancelConnectTimeout(connection: Connection) {
        connection.connectTimeout?.let(mainHandler::removeCallbacks)
        connection.connectTimeout = null
    }

    private fun scheduleConnectTimeout(connection: Connection) {
        cancelConnectTimeout(connection)
        val state = connection.state
        val timeoutMs = if (state == ConnectionState.CONNECTING) CONNECT_TIMEOUT_MS else SERVICE_SETUP_TIMEOUT_MS
        val timeout = Runnable {
            val current = connections[connection.address]
            if (current !== connection || connection.state != state || connection.readyGate.isReady) {
                return@Runnable
            }
            logInfo(
                "GATT connection timed out for ${connection.macAddress} after ${timeoutMs}ms in state=${state.name.lowercase()}",
            )
            closeConnection(connection, ERROR_OPERATION_FAILED)
        }
        connection.connectTimeout = timeout
        mainHandler.postDelayed(timeout, timeoutMs)
    }

    private fun scheduleDisconnectTimeout(connection: Connection) {
        connection.disconnectWatchdog.arm {
            val current = connections[connection.address]
            if (current !== connection || connection.state != ConnectionState.DISCONNECTING) {
                return@arm
            }
            logInfo(
                "GATT disconnect timed out for ${connection.macAddress} after ${DISCONNECT_TIMEOUT_MS}ms; " +
                    "force-closing stale connection",
            )
            closeConnection(connection, ERROR_OPERATION_FAILED)
        }
    }

    private fun completeInitialMtuNegotiation(connection: Connection, releaseReason: String) {
        if (!connection.mtuNegotiationPending) {
            return
        }
        connection.mtuNegotiationPending = false
        connection.mtuNegotiationTimeout?.let(mainHandler::removeCallbacks)
        connection.mtuNegotiationTimeout = null
        logInfo(
            "GATT initial MTU gate opened for ${connection.macAddress}: " +
                "reason=$releaseReason, mtu=${connection.mtu}, queued_ops=${connection.pendingOperations.size}, " +
                "emit_services=${connection.requests.hasServiceRequesters}",
        )
        if (connection.requests.hasServiceRequesters && connection.servicesLoaded && !connection.serviceRefreshRequired) {
            logInfo("GATT emitting deferred services for ${connection.macAddress} after initial MTU gate opened")
            emitServices(connection)
        }
        pumpOperationQueue(connection)
    }

    private fun emitDisconnected(
        address: Long,
        error: Int,
        recipients: Set<GattClient> = linkOwners.recipients(address),
        linkReleased: Boolean = true,
    ) {
        emit(
            Event.DeviceConnection(
                address = address,
                connected = false,
                mtu = 0,
                error = error,
                recipients = recipients,
                linkReleased = linkReleased,
            ),
        )
    }

    private fun emitConnectionReady(
        connection: Connection,
        recipients: Set<GattClient> = linkOwners.recipients(connection.address),
    ) {
        cancelConnectTimeout(connection)
        emit(
            Event.DeviceConnection(
                address = connection.address,
                connected = true,
                mtu = connection.mtu,
                error = 0,
                recipients = recipients,
            )
        )
    }

    private fun rebuildServiceCache(connection: Connection, services: List<BluetoothGattService>): Boolean {
        clearServiceCache(connection)
        if (services.isEmpty()) {
            return true
        }

        val layout = GattHandleLayout(
            services = services.map { service ->
                GattHandleLayout.Service(
                    uuid = service.uuid,
                    type = service.type,
                    instanceId = service.instanceId,
                    characteristics = service.characteristics.map { characteristic ->
                        GattHandleLayout.Characteristic(
                            uuid = characteristic.uuid,
                            instanceId = characteristic.instanceId,
                            properties = characteristic.properties,
                            descriptors = characteristic.descriptors.map { it.uuid },
                        )
                    },
                )
            },
        )
        val previous = connection.lastOfferedHandleTable
        val table = handleAllocator.allocate(layout, previous) ?: run {
            logInfo("GATT could not allocate synthetic handles for ${connection.macAddress}")
            return false
        }
        var nextSyntheticHandle = table.firstHandle.toLong()

        for (service in services) {
            val serviceHandle = (nextSyntheticHandle++).toInt()
            val characteristics = service.characteristics.map { characteristic ->
                val characteristicHandle = (nextSyntheticHandle++).toInt()
                connection.characteristicsByHandle[characteristicHandle] = characteristic
                connection.characteristicHandlesByCharacteristic[characteristic] = characteristicHandle

                val descriptors = characteristic.descriptors.map { descriptor ->
                    val descriptorHandle = (nextSyntheticHandle++).toInt()
                    connection.descriptorsByHandle[descriptorHandle] = descriptor
                    EspHomeProtoCodec.GattDescriptor(
                        uuid = descriptor.uuid,
                        handle = descriptorHandle,
                    )
                }

                EspHomeProtoCodec.GattCharacteristic(
                    uuid = characteristic.uuid,
                    handle = characteristicHandle,
                    properties = characteristic.properties,
                    descriptors = descriptors,
                )
            }

            connection.services += EspHomeProtoCodec.GattService(
                uuid = service.uuid,
                handle = serviceHandle,
                characteristics = characteristics,
            )
        }

        connection.handleTable = table
        connection.handlesVerified = table === previous
        logExportedServices(connection, services)
        return true
    }

    private fun retryConnection(connection: Connection) {
        logInfo("GATT connect to ${connection.macAddress} failed with status 133; trying once more")
        cancelConnectTimeout(connection)
        connections.remove(connection.address)
        closeGattQuietly(connection.gatt, "retry ${connection.macAddress}")
        startConnectionLater(CONNECT_RETRY_DELAY_MS, connection.address, connection.serviceCachePolicy)
    }

    private fun resumeScanIfNoneConnecting() {
        if (stopped) return
        val anyConnecting = pendingConnects.addresses.isNotEmpty() ||
            connections.values.any { it.state == ConnectionState.CONNECTING }
        scanPause.resumeIfNoneConnecting(anyConnecting)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun BluetoothDevice.connectGattCompat(callback: BluetoothGattCallback): BluetoothGatt? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } else {
            connectGatt(context, false, callback)
        }

    private fun createGattCallback(address: Long): BluetoothGattCallback {
        return object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                runOnMain {
                    val connection = connections[address]
                    if (stopped || connection == null || connection.gatt != gatt) {
                        closeGattQuietly(gatt, "orphan connection callback")
                        return@runOnMain
                    }

                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        if (connection.state == ConnectionState.DISCONNECTING) {
                            logInfo(
                                "GATT received a late connected callback for ${connection.macAddress} " +
                                    "while disconnecting; keeping the disconnect watchdog active",
                            )
                            if (!connection.disconnectWatchdog.isArmed) {
                                scheduleDisconnectTimeout(connection)
                            }
                            disconnectGattQuietly(gatt, connection.macAddress)
                            return@runOnMain
                        }
                        if (connection.state != ConnectionState.CONNECTING) {
                            return@runOnMain
                        }
                        cancelConnectTimeout(connection)
                        connectRetries.reset(address)
                        connection.state = ConnectionState.CONNECTED
                        logInfo("GATT connected to ${connection.macAddress}; requesting MTU $REQUESTED_MTU")
                        if (!hasConnectPermission()) {
                            closeConnection(connection, ERROR_PERMISSION_DENIED)
                            return@runOnMain
                        }
                        try {
                            beginInitialMtuNegotiation(connection)
                            emit(Event.DeviceLinkConnected(address = connection.address))
                            val mtuRequestStarted = gatt.requestMtu(REQUESTED_MTU)
                            resumeScanIfNoneConnecting()
                            val platformServicesLoaded =
                                connection.serviceCachePolicy == GattServiceCachePolicy.PREFER_PLATFORM_CACHE &&
                                    !connection.serviceRefreshRequired &&
                                    tryPopulateServiceCacheFromPlatform(connection, "connection setup")
                            if (connection.readyGate.onLinkConnected(platformServicesLoaded)) {
                                emitConnectionReady(connection)
                            } else {
                                scheduleConnectTimeout(connection)
                                requestServiceDiscovery(connection, "connection setup")
                            }
                            if (!mtuRequestStarted) {
                                logInfo("GATT MTU request returned false for ${connection.macAddress}; continuing with default MTU ${connection.mtu}")
                                completeInitialMtuNegotiation(connection, "requestMtu returned false")
                            }
                        } catch (securityException: SecurityException) {
                            onError("MTU request permission denied for ${connection.macAddress}: ${securityException.message}")
                            closeConnection(connection, ERROR_PERMISSION_DENIED)
                        }
                        return@runOnMain
                    }

                    if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        val shouldRetry = connectRetries.onDisconnected(
                            address = address,
                            status = status,
                            wasConnecting = connection.state == ConnectionState.CONNECTING,
                        )
                        if (shouldRetry) {
                            retryConnection(connection)
                            return@runOnMain
                        }
                        val error = if (status == BluetoothGatt.GATT_SUCCESS) 0 else status
                        logInfo("GATT disconnected from ${connection.macAddress}: status=$status error=$error")
                        closeConnection(connection, error)
                        return@runOnMain
                    }

                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        closeConnection(connection, status)
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt != gatt || connection.state != ConnectionState.CONNECTED) {
                        return@runOnMain
                    }
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        connection.mtu = mtu
                        logInfo("GATT MTU changed for ${connection.macAddress}: mtu=$mtu")
                    } else {
                        logInfo(
                            "GATT MTU request failed for ${connection.macAddress}: " +
                                "status=$status, continuing with mtu=${connection.mtu}",
                        )
                    }
                    completeInitialMtuNegotiation(connection, "onMtuChanged status=$status")
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt != gatt || connection.state != ConnectionState.CONNECTED) {
                        return@runOnMain
                    }

                    val inFlight = connection.operation.current
                    if (inFlight !is PendingOperation.DiscoverServices) {
                        return@runOnMain
                    }

                    if (connection.discardNextServiceDiscoveryResult) {
                        connection.discardNextServiceDiscoveryResult = false
                        logInfo("GATT discarded pre-bond discovery result for ${connection.macAddress}")
                        completeOperation(connection)
                        return@runOnMain
                    }
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failOperation(connection, 0, status)
                        return@runOnMain
                    }

                    val services = getGattServicesOrNull(connection) ?: run {
                        failOperation(connection, 0, ERROR_PERMISSION_DENIED)
                        return@runOnMain
                    }
                    if (services.isEmpty() && !connection.readyGate.isReady) {
                        logInfo("GATT discovery returned no services during setup for ${connection.macAddress}")
                        failOperation(connection, 0, ERROR_OPERATION_FAILED)
                        return@runOnMain
                    }
                    if (!rebuildServiceCache(connection, services)) {
                        failOperation(connection, 0, ERROR_NO_RESOURCES)
                        return@runOnMain
                    }
                    connection.servicesLoaded = true
                    connection.serviceRefreshRequired = false
                    logDiscoveredServices(connection, services, "discoverServices()")
                    if (connection.readyGate.onServicesDiscovered()) {
                        logInfo(
                            "GATT service table ready for ${connection.macAddress}; " +
                                "emitting delayed connection-ready response",
                        )
                        emitConnectionReady(connection)
                    }
                    connection.pairingClient?.let { client ->
                        connection.pairingClient = null
                        emit(Event.DevicePairing(address, true, 0, client))
                        logInfo("GATT services ready after pair for ${connection.macAddress}")
                    }
                    if (connection.requests.hasServiceRequesters) {
                        emitServices(connection)
                    }
                    completeOperation(connection)
                }
            }

            @Deprecated("Used for the legacy callback on API 21–32.")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) = onCharacteristicRead(gatt, characteristic, characteristicValueLegacy(characteristic), status)

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) = handleResult(gatt, status, value.copyOf()) {
                it is PendingOperation.ReadCharacteristic && it.characteristic.matches(characteristic)
            }

            @Deprecated("Used for the legacy callback on API 21–32.")
            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) = onDescriptorRead(gatt, descriptor, status, descriptorValueLegacy(descriptor))

            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
                value: ByteArray,
            ) = handleResult(gatt, status, value.copyOf()) {
                it is PendingOperation.ReadDescriptor && it.descriptor.matches(descriptor)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) = handleResult(gatt, status) {
                it is PendingOperation.WriteCharacteristic && it.characteristic.matches(characteristic)
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) = handleResult(gatt, status) {
                when (it) {
                    is PendingOperation.WriteDescriptor -> it.descriptor.matches(descriptor)
                    is PendingOperation.NotifyHandle -> it.descriptor?.matches(descriptor) == true
                    else -> false
                }
            }

            private fun handleResult(
                gatt: BluetoothGatt,
                status: Int,
                value: ByteArray? = null,
                matches: (PendingOperation) -> Boolean,
            ) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt !== gatt || connection.state != ConnectionState.CONNECTED) return@runOnMain
                    val slot = connection.operation
                    val operation = slot.current ?: return@runOnMain
                    if (!matches(operation)) return@runOnMain
                    val client = operation.replyTo
                    when {
                        slot.detached -> completeOperation(connection)
                        status != BluetoothGatt.GATT_SUCCESS -> failOperation(connection, operation.errorHandle, status)
                        client == null -> completeOperation(connection)
                        operation is PendingOperation.NotifyHandle -> finishNotify(connection, operation)
                        else -> {
                            val handle = operation.errorHandle
                            if (value == null) {
                                emit(Event.GattWrite(address, handle, client))
                            } else {
                                emit(Event.GattRead(address, handle, value, client))
                            }
                            completeOperation(connection)
                        }
                    }
                }
            }

            @Deprecated("Used for the legacy callback on API 21–32.")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                handleCharacteristicChanged(gatt, characteristic, characteristicValueLegacy(characteristic))
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                handleCharacteristicChanged(gatt, characteristic, value)
            }

            private fun handleCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt != gatt ||
                        connection.state != ConnectionState.CONNECTED ||
                        !canUseHandleLayout(connection)
                    ) {
                        return@runOnMain
                    }
                    val handle = resolveCharacteristicHandle(connection, characteristic) ?: return@runOnMain

                    // A peripheral may send its first value before the descriptor write callback.
                    val pending = connection.operation.current as? PendingOperation.NotifyHandle
                    val recipients = if (pending != null && pending.enable && pending.handle == handle &&
                        !connection.operation.detached && linkOwners.owns(address, pending.client)
                    ) {
                        connection.requests.notificationRecipients(handle) + pending.client
                    } else {
                        connection.requests.notificationRecipients(handle)
                    }
                    if (recipients.isEmpty()) return@runOnMain
                    emit(
                        Event.GattNotifyData(
                            recipients = recipients,
                            address = address,
                            handle = handle,
                            data = value.copyOf(),
                        )
                    )
                    logInfo("GATT notify data for ${connection.macAddress}: handle=$handle, bytes=${value.size}")
                }
            }
        }
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED

    // Permission may be revoked between the permission check and the adapter query.
    private inline fun enabledAdapterOrFail(fail: (Int) -> Nothing): BluetoothAdapter {
        if (!hasConnectPermission()) fail(ERROR_PERMISSION_DENIED)
        val local = try {
            adapter?.takeIf { it.isEnabled }
        } catch (_: SecurityException) {
            fail(ERROR_PERMISSION_DENIED)
        }
        return local ?: fail(ERROR_NOT_CONNECTED)
    }

    private fun resolveDevice(adapter: BluetoothAdapter, address: Long): BluetoothDevice? {
        if (!hasConnectPermission()) {
            return null
        }
        val macAddress = ProxyIdentity.longToMac(address)
        return runCatching { lastSeenDevice(macAddress) ?: adapter.getRemoteDevice(macAddress) }.getOrNull()
    }

    private fun registerBondReceiverIfNeeded(): Boolean {
        if (bondReceiverRegistered) return true
        // Bluetooth can run under a separate privileged UID. Keep this exported
        // receiver restricted to the system-protected bond state action.
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        try {
            ContextCompat.registerReceiver(context, bondStateReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (error: RuntimeException) {
            onError("Cannot register Bluetooth bond listener: ${error.message}")
            return false
        }
        bondReceiverRegistered = true
        return true
    }

    private fun unregisterBondReceiverIfNeeded() {
        if (!bondReceiverRegistered) {
            return
        }
        runCatching {
            context.unregisterReceiver(bondStateReceiver)
        }
        bondReceiverRegistered = false
    }

    private fun onBondStateChanged(address: Long, bondState: Int, previousBondState: Int) {
        val request = pendingBondActions[address] ?: return
        val client = request.client
        when (request.action) {
            BondAction.PAIR -> {
                if (bondState == BluetoothDevice.BOND_BONDED) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    val connection = connections[address]
                    if (connection != null && connection.state == ConnectionState.CONNECTED) {
                        connection.pairingClient = client
                        logInfo("GATT bond state changed for ${connection.macAddress}: ${bondStateLabel(previousBondState)} -> ${bondStateLabel(bondState)}")
                        preparePostBondServiceRefresh(connection)
                    } else {
                        emit(Event.DevicePairing(client = client, address = address, paired = true, error = 0))
                    }
                } else if (bondState == BluetoothDevice.BOND_NONE && previousBondState == BluetoothDevice.BOND_BONDING) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    emit(Event.DevicePairing(client = client, address = address, paired = false, error = ERROR_OPERATION_FAILED))
                }
            }

            BondAction.UNPAIR -> {
                if (bondState == BluetoothDevice.BOND_NONE) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    emit(Event.DeviceUnpairing(client = client, address = address, success = true, error = 0))
                } else if (bondState == BluetoothDevice.BOND_BONDED && previousBondState == BluetoothDevice.BOND_BONDED) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    emit(Event.DeviceUnpairing(client = client, address = address, success = false, error = ERROR_OPERATION_FAILED))
                }
            }
        }
    }

    private fun startBondRequest(address: Long, request: BondRequest) {
        pendingBondActions[address] = request
        val timeout = Runnable {
            runOnMain {
                if (pendingBondActions[address] !== request) return@runOnMain
                failPendingBond(address, ERROR_OPERATION_FAILED)
            }
        }
        pendingBondTimeouts[address] = timeout
        mainHandler.postDelayed(timeout, BOND_TIMEOUT_MS)
    }

    private fun failPendingBond(address: Long, error: Int) {
        val request = pendingBondActions.remove(address) ?: return
        clearBondTimeout(address)
        when (request.action) {
            BondAction.PAIR -> emit(Event.DevicePairing(address, false, error, request.client))
            BondAction.UNPAIR -> emit(Event.DeviceUnpairing(address, false, error, request.client))
        }
    }

    private fun clearBondTimeout(address: Long) {
        pendingBondTimeouts.remove(address)?.let(mainHandler::removeCallbacks)
    }

    private fun invokeRefresh(gatt: BluetoothGatt): Boolean {
        return runCatching {
            val refreshMethod = gatt.javaClass.getMethod("refresh")
            refreshMethod.invoke(gatt) as? Boolean ?: false
        }.getOrElse {
            onError("BluetoothGatt.refresh() failed: ${it.message}")
            false
        }
    }

    private fun logDiscoveredServices(connection: Connection, services: List<BluetoothGattService>, source: String) {
        val serviceSummary = if (services.isEmpty()) {
            "none"
        } else {
            services.take(8).joinToString(",") { it.uuid.toString() } +
                if (services.size > 8) ",..." else ""
        }
        val characteristicCount = services.sumOf { it.characteristics.size }
        logInfo(
            "GATT services discovered for ${connection.macAddress} via $source: " +
                "services=${services.size}, characteristics=$characteristicCount, uuids=$serviceSummary",
        )
    }

    private fun logExportedServices(connection: Connection, services: List<BluetoothGattService>) {
        val exported = connection.services
        if (services.isEmpty() || exported.isEmpty()) {
            return
        }

        val summary = services.zip(exported).joinToString(",") { (platformService, exportedService) ->
            "${platformService.uuid}@android_instance=${platformService.instanceId}->proxy_handle=${exportedService.handle}"
        }
        logInfo("GATT exported service table for ${connection.macAddress}: $summary")
    }

    private fun BluetoothGattCharacteristic.matches(other: BluetoothGattCharacteristic): Boolean =
        this === other || (instanceId == other.instanceId && uuid == other.uuid)

    private fun BluetoothGattDescriptor.matches(other: BluetoothGattDescriptor): Boolean {
        if (this === other) return true
        val parent = characteristic ?: return false
        return uuid == other.uuid && parent.matches(other.characteristic ?: return false)
    }

    private fun resolveCharacteristicHandle(
        connection: Connection,
        characteristic: BluetoothGattCharacteristic,
    ): Int? {
        connection.characteristicHandlesByCharacteristic[characteristic]?.let { return it }

        val resolved = connection.characteristicsByHandle.entries.firstOrNull { (_, cached) ->
            cached.matches(characteristic)
        }?.key ?: return null

        connection.characteristicHandlesByCharacteristic[characteristic] = resolved
        return resolved
    }

    private fun characteristicSupportsIndication(characteristic: BluetoothGattCharacteristic): Boolean {
        return characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
    }

    private fun describeCharacteristicProperties(properties: Int): String {
        val flags = buildList {
            if (properties and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) add("broadcast")
            if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("read")
            if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("write_no_rsp")
            if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("write")
            if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("notify")
            if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("indicate")
            if (properties and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) add("signed_write")
            if (properties and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) add("extended")
        }
        return if (flags.isEmpty()) "none" else flags.joinToString("|")
    }

    private fun bondStateLabel(state: Int): String {
        return when (state) {
            BluetoothDevice.BOND_NONE -> "none"
            BluetoothDevice.BOND_BONDING -> "bonding"
            BluetoothDevice.BOND_BONDED -> "bonded"
            else -> state.toString()
        }
    }

    // A null error cancels a request whose client has left, without sending a late reply.
    private fun finishClearCacheSession(address: Long, error: Int?) {
        val session = pendingClearCacheSessions.remove(address) ?: return
        session.timeout?.let(mainHandler::removeCallbacks)

        disconnectGattQuietly(session.gatt, "clear-cache $address")
        closeGattQuietly(session.gatt, "clear-cache $address")

        publishAllocationIfChanged()
        if (error != null) {
            emit(Event.DeviceClearCache(address, error == 0, error, session.client))
        }
    }

    private fun getGattServicesOrNull(connection: Connection): List<BluetoothGattService>? {
        if (!hasConnectPermission()) {
            return null
        }
        return try {
            connection.gatt.services
        } catch (securityException: SecurityException) {
            onError("Permission denied while reading services for ${connection.macAddress}: ${securityException.message}")
            null
        }
    }

    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
        writeType: Int,
    ): Boolean {
        if (!hasConnectPermission()) {
            return false
        }
        characteristic.writeType = writeType
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                gatt.writeCharacteristic(characteristic, data, writeType) == BluetoothStatusCodes.SUCCESS
            } catch (securityException: SecurityException) {
                onError("Permission denied while writing characteristic: ${securityException.message}")
                false
            }
        } else {
            writeCharacteristicLegacy(gatt, characteristic, data)
        }
    }

    private fun writeCharacteristicLegacy(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
    ): Boolean {
        val setValueMethod = BluetoothGattCharacteristic::class.java.getMethod("setValue", ByteArray::class.java)
        val setValueOk = setValueMethod.invoke(characteristic, data) as? Boolean ?: false
        if (!setValueOk) {
            return false
        }
        val writeMethod = BluetoothGatt::class.java.getMethod(
            "writeCharacteristic",
            BluetoothGattCharacteristic::class.java,
        )
        return writeMethod.invoke(gatt, characteristic) as? Boolean ?: false
    }

    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        data: ByteArray,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return hasConnectPermission() && writeDescriptorLegacy(gatt, descriptor, data)
        }
        return try {
            gatt.writeDescriptor(descriptor, data) == BluetoothStatusCodes.SUCCESS
        } catch (securityException: SecurityException) {
            onError("Permission denied while writing descriptor: ${securityException.message}")
            false
        }
    }

    private fun writeDescriptorLegacy(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        data: ByteArray,
    ): Boolean {
        val setValueMethod = BluetoothGattDescriptor::class.java.getMethod("setValue", ByteArray::class.java)
        val setValueOk = setValueMethod.invoke(descriptor, data) as? Boolean ?: false
        if (!setValueOk) {
            return false
        }
        val writeMethod = BluetoothGatt::class.java.getMethod(
            "writeDescriptor",
            BluetoothGattDescriptor::class.java,
        )
        return writeMethod.invoke(gatt, descriptor) as? Boolean ?: false
    }

    private fun characteristicValueLegacy(characteristic: BluetoothGattCharacteristic): ByteArray {
        val getValueMethod = BluetoothGattCharacteristic::class.java.getMethod("getValue")
        return (getValueMethod.invoke(characteristic) as? ByteArray)?.copyOf() ?: ByteArray(0)
    }

    private fun descriptorValueLegacy(descriptor: BluetoothGattDescriptor): ByteArray {
        val getValueMethod = BluetoothGattDescriptor::class.java.getMethod("getValue")
        return (getValueMethod.invoke(descriptor) as? ByteArray)?.copyOf() ?: ByteArray(0)
    }

    private fun disconnectGattQuietly(gatt: BluetoothGatt, label: String): Boolean =
        hasConnectPermission() && try {
            gatt.disconnect()
            true
        } catch (securityException: SecurityException) {
            onError("Permission denied while disconnecting $label: ${securityException.message}")
            false
        }

    private fun closeGattQuietly(gatt: BluetoothGatt, label: String) {
        if (!hasConnectPermission()) {
            return
        }
        try {
            gatt.close()
        } catch (securityException: SecurityException) {
            onError("Permission denied while closing $label: ${securityException.message}")
        }
    }

    companion object {
        private const val DEFAULT_MAX_CONNECTIONS = 5
        private const val CONNECT_RETRY_DELAY_MS = 1_000L
        private const val MAX_OFFERED_HANDLE_TABLES = 256
        private const val DEFAULT_MTU = 23
        private const val REQUESTED_MTU = 517
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val SERVICE_SETUP_TIMEOUT_MS = 30_000L
        private const val DISCONNECT_TIMEOUT_MS = 10_000L
        private const val OPERATION_TIMEOUT_MS = 30_000L
        private const val MAX_PENDING_OPERATIONS = 64
        private const val INITIAL_MTU_TIMEOUT_MS = 1_500L
        private const val BOND_TIMEOUT_MS = 15_000L
        private const val CLEAR_CACHE_TIMEOUT_MS = 12_000L

        private const val ERROR_NOT_CONNECTED = -1
        private const val ERROR_INVALID_HANDLE = 1
        private const val ERROR_NO_RESOURCES = -12
        private const val ERROR_PERMISSION_DENIED = -13
        private const val ERROR_BUSY = -16
        private const val ERROR_OPERATION_FAILED = -95

        private val CLIENT_CHARACTERISTIC_CONFIG_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val handleAllocator = GattHandleAllocator()
    }
}
