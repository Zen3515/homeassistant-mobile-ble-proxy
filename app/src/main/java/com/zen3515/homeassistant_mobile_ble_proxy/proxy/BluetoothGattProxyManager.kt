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
import java.util.IdentityHashMap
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
        ) : Event

        data class DevicePairing(
            val address: Long,
            val paired: Boolean,
            val error: Int,
        ) : Event

        data class DeviceUnpairing(
            val address: Long,
            val success: Boolean,
            val error: Int,
        ) : Event

        data class DeviceClearCache(
            val address: Long,
            val success: Boolean,
            val error: Int,
        ) : Event

        data class ConnectionsChanged(
            val free: Int,
            val limit: Int,
            val allocated: List<Long>,
        ) : Event

        data class GattServicesComplete(
            val address: Long,
            val services: List<EspHomeProtoCodec.GattService>,
        ) : Event

        class GattRead(
            val address: Long,
            val handle: Int,
            val data: ByteArray,
        ) : Event

        data class GattWrite(
            val address: Long,
            val handle: Int,
        ) : Event

        data class GattNotify(
            val address: Long,
            val handle: Int,
        ) : Event

        class GattNotifyData(
            val address: Long,
            val handle: Int,
            val data: ByteArray,
        ) : Event

        data class GattError(
            val address: Long,
            val handle: Int,
            val error: Int,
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

    private class ClearCacheSession(
        val gatt: BluetoothGatt,
        var completed: Boolean = false,
        var timeout: Runnable? = null,
    )

    private sealed interface PendingOperation {
        val errorHandle: Int

        data object DiscoverServices : PendingOperation {
            override val errorHandle: Int = 0
        }

        data class ReadCharacteristic(
            val handle: Int,
            val characteristic: BluetoothGattCharacteristic,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        data class ReadDescriptor(
            val handle: Int,
            val descriptor: BluetoothGattDescriptor,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        class WriteCharacteristic(
            val handle: Int,
            val characteristic: BluetoothGattCharacteristic,
            val data: ByteArray,
            val withResponse: Boolean,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        class WriteDescriptor(
            val handle: Int,
            val descriptor: BluetoothGattDescriptor,
            val data: ByteArray,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        class Notify(
            val handle: Int,
            val characteristic: BluetoothGattCharacteristic,
            val clientConfigDescriptor: BluetoothGattDescriptor,
            val enable: Boolean,
        ) : PendingOperation {
            override val errorHandle: Int = handle
        }

        data class NotifyHandle(
            val handle: Int,
            val enable: Boolean,
        ) : PendingOperation {
            override val errorHandle: Int = handle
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
        var emitServicesAfterDiscovery: Boolean = false
        var emitServicesAfterMtu: Boolean = false
        var emitPairingSuccessAfterDiscovery: Boolean = false
        val services: MutableList<EspHomeProtoCodec.GattService> = mutableListOf()
        val characteristicsByHandle: MutableMap<Int, BluetoothGattCharacteristic> = mutableMapOf()
        val cccdValues: IdentityHashMap<BluetoothGattDescriptor, ByteArray> = IdentityHashMap()
        val characteristicHandlesByCharacteristic: MutableMap<BluetoothGattCharacteristic, Int> = mutableMapOf()
        val descriptorsByHandle: MutableMap<Int, BluetoothGattDescriptor> = mutableMapOf()

        val pendingOperations: ArrayDeque<PendingOperation> = ArrayDeque()
        var inFlightOperation: PendingOperation? = null
        val teardownGuard = ConnectionTeardownGuard()
    }

    private val bluetoothManager: BluetoothManager? = context.getSystemService<BluetoothManager>()
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectRetries = mutableMapOf<Long, Int>()
    private var scanPausedForConnect: BluetoothScanPauseToken? = null
    private val connections = linkedMapOf<Long, Connection>()
    private val offeredHandleTables = linkedMapOf<Long, GattHandleTable>()
    private val pendingBondActions = mutableMapOf<Long, BondAction>()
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

    fun handleDeviceRequest(request: EspHomeProtoCodec.DeviceRequest) {
        runOnMain {
            when (request.requestType) {
                EspHomeProtoCodec.BluetoothDeviceRequestType.CONNECT -> connectDevice(
                    address = request.address,
                    serviceCachePolicy = GattServiceCachePolicy.LEGACY,
                )

                EspHomeProtoCodec.BluetoothDeviceRequestType.CONNECT_V3_WITH_CACHE -> connectDevice(
                    address = request.address,
                    serviceCachePolicy = GattServiceCachePolicy.PREFER_PLATFORM_CACHE,
                )

                EspHomeProtoCodec.BluetoothDeviceRequestType.CONNECT_V3_WITHOUT_CACHE,
                -> connectDevice(
                    address = request.address,
                    serviceCachePolicy = GattServiceCachePolicy.FORCE_DISCOVERY,
                )

                EspHomeProtoCodec.BluetoothDeviceRequestType.DISCONNECT -> disconnectDevice(request.address)

                EspHomeProtoCodec.BluetoothDeviceRequestType.PAIR -> handlePairRequest(request.address)
                EspHomeProtoCodec.BluetoothDeviceRequestType.UNPAIR -> handleUnpairRequest(request.address)
                EspHomeProtoCodec.BluetoothDeviceRequestType.CLEAR_CACHE -> handleClearCacheRequest(request.address)
            }
        }
    }

    fun handleGetServices(address: Long) {
        runOnMain {
            val connection = connections[address]
            if (connection == null || connection.state != ConnectionState.CONNECTED) {
                emit(Event.GattError(address = address, handle = 0, error = ERROR_NOT_CONNECTED))
                return@runOnMain
            }

            if (connection.servicesLoaded && !connection.serviceRefreshRequired) {
                connection.emitServicesAfterDiscovery = false
                if (connection.mtuNegotiationPending) {
                    deferServicesUntilInitialMtu(connection, "already-loaded services")
                } else {
                    emitServices(connection)
                }
                return@runOnMain
            }

            if (connection.serviceCachePolicy.allowsPlatformCache &&
                !connection.serviceRefreshRequired &&
                tryPopulateServiceCacheFromPlatform(connection, "get_services request")
            ) {
                connection.emitServicesAfterDiscovery = false
                if (connection.mtuNegotiationPending) {
                    deferServicesUntilInitialMtu(connection, "platform cache")
                } else {
                    emitServices(connection)
                }
                return@runOnMain
            }

            connection.emitServicesAfterDiscovery = true
            requestServiceDiscovery(connection, "get_services request")
        }
    }

    fun handleRead(request: EspHomeProtoCodec.AddressHandle) {
        runOnMain {
            val connection = connections[request.address]
            if (connection == null || connection.state != ConnectionState.CONNECTED) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_NOT_CONNECTED))
                return@runOnMain
            }

            if (!ensureServiceCache(connection, request.handle)) {
                return@runOnMain
            }
            val characteristic = connection.characteristicsByHandle[request.handle]
            if (characteristic == null) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_INVALID_HANDLE))
                return@runOnMain
            }

            enqueueOperation(connection, PendingOperation.ReadCharacteristic(request.handle, characteristic))
        }
    }

    fun handleWrite(request: EspHomeProtoCodec.GattWriteRequest) {
        runOnMain {
            val connection = connections[request.address]
            if (connection == null || connection.state != ConnectionState.CONNECTED) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_NOT_CONNECTED))
                return@runOnMain
            }

            if (!ensureServiceCache(connection, request.handle)) {
                return@runOnMain
            }
            val characteristic = connection.characteristicsByHandle[request.handle]
            if (characteristic == null) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_INVALID_HANDLE))
                return@runOnMain
            }

            enqueueOperation(
                connection,
                PendingOperation.WriteCharacteristic(
                    handle = request.handle,
                    characteristic = characteristic,
                    data = request.data,
                    withResponse = request.response,
                ),
            )
        }
    }

    fun handleReadDescriptor(request: EspHomeProtoCodec.AddressHandle) {
        runOnMain {
            val connection = connections[request.address]
            if (connection == null || connection.state != ConnectionState.CONNECTED) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_NOT_CONNECTED))
                return@runOnMain
            }

            if (!ensureServiceCache(connection, request.handle)) {
                return@runOnMain
            }
            val descriptor = connection.descriptorsByHandle[request.handle]
            if (descriptor == null) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_INVALID_HANDLE))
                return@runOnMain
            }

            enqueueOperation(connection, PendingOperation.ReadDescriptor(request.handle, descriptor))
        }
    }

    fun handleWriteDescriptor(request: EspHomeProtoCodec.GattWriteDescriptorRequest) {
        runOnMain {
            val connection = connections[request.address]
            if (connection == null || connection.state != ConnectionState.CONNECTED) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_NOT_CONNECTED))
                return@runOnMain
            }

            if (!ensureServiceCache(connection, request.handle)) {
                return@runOnMain
            }
            val descriptor = connection.descriptorsByHandle[request.handle]
            if (descriptor == null) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_INVALID_HANDLE))
                return@runOnMain
            }

            enqueueOperation(
                connection,
                PendingOperation.WriteDescriptor(
                    handle = request.handle,
                    descriptor = descriptor,
                    data = request.data,
                ),
            )
        }
    }

    fun handleNotify(request: EspHomeProtoCodec.GattNotifyRequest) {
        runOnMain {
            val connection = connections[request.address]
            if (connection == null || connection.state != ConnectionState.CONNECTED) {
                emit(Event.GattError(address = request.address, handle = request.handle, error = ERROR_NOT_CONNECTED))
                return@runOnMain
            }

            enqueueOperation(
                connection,
                PendingOperation.NotifyHandle(
                    handle = request.handle,
                    enable = request.enable,
                ),
            )
        }
    }

    fun createBondIfUnbonded(address: Long): Boolean {
        val connection = connections[address] ?: return false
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

    private fun handlePairRequest(address: Long) {
        if (!hasConnectPermission()) {
            emit(Event.DevicePairing(address = address, paired = false, error = ERROR_PERMISSION_DENIED))
            return
        }

        val localAdapter = adapter
        if (localAdapter == null || !localAdapter.isEnabled) {
            emit(Event.DevicePairing(address = address, paired = false, error = ERROR_NOT_CONNECTED))
            return
        }

        val device = resolveDevice(localAdapter, address) ?: run {
            emit(Event.DevicePairing(address = address, paired = false, error = ERROR_INVALID_HANDLE))
            return
        }

        val bondState = try {
            device.bondState
        } catch (securityException: SecurityException) {
            emit(Event.DevicePairing(address = address, paired = false, error = ERROR_PERMISSION_DENIED))
            onError("Pair request permission denied for ${device.address}: ${securityException.message}")
            return
        }

        if (bondState == BluetoothDevice.BOND_BONDED) {
            connections[address]?.takeIf { it.state == ConnectionState.CONNECTED }?.let { connection ->
                logInfo("GATT pair request for ${connection.macAddress}: already bonded, responding without rediscovery")
            }
            emit(Event.DevicePairing(address = address, paired = true, error = 0))
            return
        }

        registerBondReceiverIfNeeded()
        clearBondTimeout(address)
        pendingBondActions[address] = BondAction.PAIR
        scheduleBondTimeout(address, BondAction.PAIR)

        if (bondState == BluetoothDevice.BOND_BONDING) {
            return
        }

        val started = try {
            device.createBond()
        } catch (securityException: SecurityException) {
            emit(Event.DevicePairing(address = address, paired = false, error = ERROR_PERMISSION_DENIED))
            onError("Pair request permission denied for ${device.address}: ${securityException.message}")
            return
        } catch (throwable: Throwable) {
            onError("Pair request failed to start for ${device.address}: ${throwable.message}")
            false
        }

        if (!started) {
            pendingBondActions.remove(address)
            clearBondTimeout(address)
            emit(Event.DevicePairing(address = address, paired = false, error = ERROR_OPERATION_FAILED))
        }
    }

    private fun handleUnpairRequest(address: Long) {
        if (!hasConnectPermission()) {
            emit(Event.DeviceUnpairing(address = address, success = false, error = ERROR_PERMISSION_DENIED))
            return
        }

        val localAdapter = adapter
        if (localAdapter == null || !localAdapter.isEnabled) {
            emit(Event.DeviceUnpairing(address = address, success = false, error = ERROR_NOT_CONNECTED))
            return
        }

        val device = resolveDevice(localAdapter, address) ?: run {
            emit(Event.DeviceUnpairing(address = address, success = false, error = ERROR_INVALID_HANDLE))
            return
        }

        val bondState = try {
            device.bondState
        } catch (securityException: SecurityException) {
            emit(Event.DeviceUnpairing(address = address, success = false, error = ERROR_PERMISSION_DENIED))
            onError("Unpair request permission denied for ${device.address}: ${securityException.message}")
            return
        }

        if (bondState == BluetoothDevice.BOND_NONE) {
            emit(Event.DeviceUnpairing(address = address, success = true, error = 0))
            return
        }

        registerBondReceiverIfNeeded()
        clearBondTimeout(address)
        pendingBondActions[address] = BondAction.UNPAIR
        scheduleBondTimeout(address, BondAction.UNPAIR)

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
            emit(Event.DeviceUnpairing(address = address, success = false, error = ERROR_OPERATION_FAILED))
        }
    }

    private fun handleClearCacheRequest(address: Long) {
        if (!hasConnectPermission()) {
            emit(Event.DeviceClearCache(address = address, success = false, error = ERROR_PERMISSION_DENIED))
            return
        }

        val localAdapter = adapter
        if (localAdapter == null || !localAdapter.isEnabled) {
            emit(Event.DeviceClearCache(address = address, success = false, error = ERROR_NOT_CONNECTED))
            return
        }

        val existing = connections[address]
        if (existing != null) {
            val refreshed = invokeRefresh(existing.gatt)
            emit(
                Event.DeviceClearCache(
                    address = address,
                    success = refreshed,
                    error = if (refreshed) 0 else ERROR_OPERATION_FAILED,
                )
            )
            return
        }

        if (pendingClearCacheSessions.containsKey(address)) {
            emit(Event.DeviceClearCache(address = address, success = false, error = ERROR_BUSY))
            return
        }

        val device = resolveDevice(localAdapter, address) ?: run {
            emit(Event.DeviceClearCache(address = address, success = false, error = ERROR_INVALID_HANDLE))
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

                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        val refreshed = invokeRefresh(gatt)
                        session.completed = true
                        emit(
                            Event.DeviceClearCache(
                                address = address,
                                success = refreshed,
                                error = if (refreshed) 0 else ERROR_OPERATION_FAILED,
                            )
                        )
                        disconnectGattQuietly(gatt, "clear-cache $address")
                        return@runOnMain
                    }

                    if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        finishClearCacheSession(
                            address = address,
                            success = session.completed,
                            error = if (session.completed || status == BluetoothGatt.GATT_SUCCESS) 0 else status,
                        )
                    }
                }
            }
        }

        val gatt = try {
            device.connectGattCompat(callback)
        } catch (securityException: SecurityException) {
            emit(Event.DeviceClearCache(address = address, success = false, error = ERROR_PERMISSION_DENIED))
            onError("Clear cache connection permission denied for ${device.address}: ${securityException.message}")
            null
        } catch (throwable: Throwable) {
            onError("Clear cache connection failed for ${device.address}: ${throwable.message}")
            null
        }

        if (gatt == null) {
            emit(Event.DeviceClearCache(address = address, success = false, error = ERROR_OPERATION_FAILED))
            return
        }

        val session = ClearCacheSession(gatt = gatt)
        val timeout = Runnable {
            runOnMain {
                val pending = pendingClearCacheSessions[address] ?: return@runOnMain
                if (pending.completed) {
                    return@runOnMain
                }
                finishClearCacheSession(address = address, success = false, error = ERROR_OPERATION_FAILED)
            }
        }
        session.timeout = timeout
        pendingClearCacheSessions[address] = session
        mainHandler.postDelayed(timeout, CLEAR_CACHE_TIMEOUT_MS)
    }

    fun stop() {
        runOnMain {
            val existing = connections.values.toList()
            connections.clear()
            offeredHandleTables.clear()
            updateAllocatedSnapshot()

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
        allocatedSnapshot = connections.keys.toList()
    }

    private fun ensureServiceCache(connection: Connection, requestHandle: Int): Boolean {
        if (connection.servicesLoaded && !connection.serviceRefreshRequired) {
            return verifyHandleLayout(connection, requestHandle)
        }

        if (connection.serviceRefreshRequired) {
            emit(Event.GattError(address = connection.address, handle = requestHandle, error = ERROR_BUSY))
            logInfo("GATT operation waiting for post-pair service refresh on ${connection.macAddress}")
            return false
        }

        if (connection.serviceCachePolicy.allowsPlatformCache &&
            tryPopulateServiceCacheFromPlatform(connection, "platform cache")
        ) {
            return verifyHandleLayout(connection, requestHandle)
        }

        emit(Event.GattError(address = connection.address, handle = requestHandle, error = ERROR_INVALID_HANDLE))
        return false
    }

    private fun canUseHandleLayout(connection: Connection): Boolean =
        connection.serviceCachePolicy == GattServiceCachePolicy.LEGACY ||
            (connection.readyGate.isReady && connection.handlesVerified)

    private fun verifyHandleLayout(connection: Connection, handle: Int): Boolean {
        if (canUseHandleLayout(connection)) {
            return true
        }
        logInfo("GATT handle $handle rejected for ${connection.macAddress}: request the current service table")
        emit(Event.GattError(address = connection.address, handle = handle, error = ERROR_INVALID_HANDLE))
        return false
    }

    private fun emitServices(connection: Connection) {
        connection.emitServicesAfterMtu = false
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
            )
        )
    }

    private fun deferServicesUntilInitialMtu(connection: Connection, source: String) {
        connection.emitServicesAfterMtu = true
        logInfo(
            "GATT services ready for ${connection.macAddress} from $source; " +
                "waiting for initial MTU gate before emitting",
        )
    }

    private fun enqueueOperation(connection: Connection, operation: PendingOperation) {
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
        val inFlight = connection.inFlightOperation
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
        if (connection.state != ConnectionState.CONNECTED || connection.inFlightOperation != null) {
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
        connection.inFlightOperation = operation

        if (!hasConnectPermission()) {
            failOperation(connection, operation.errorHandle, ERROR_PERMISSION_DENIED)
            return
        }

        var cccdWriteSkipped = false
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
                    val isCccd = operation.descriptor.uuid == CLIENT_CHARACTERISTIC_CONFIG_UUID
                    when {
                        // Home Assistant writes the CCCD again after a notify request has set it. Matter devices
                        // disconnect on that repeat, so a write of the value already set is not sent.
                        isCccd && connection.cccdValues[operation.descriptor] contentEquals operation.data -> {
                            logInfo("GATT CCCD write skipped for ${connection.macAddress}: handle=${operation.handle} already holds the same value")
                            cccdWriteSkipped = true
                            true
                        }
                        isCccd -> writeCccd(connection, operation.descriptor, operation.data)
                        else -> writeDescriptorCompat(
                            gatt = connection.gatt,
                            descriptor = operation.descriptor,
                            data = operation.data,
                        )
                    }
                }

                is PendingOperation.Notify -> {
                    val cccdValue = when {
                        operation.enable && characteristicSupportsIndication(operation.characteristic) ->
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
                            "handle=${operation.handle}, uuid=${operation.characteristic.uuid}, mode=$notifyMode",
                    )
                    val subscribed = connection.gatt.setCharacteristicNotification(
                        operation.characteristic,
                        operation.enable,
                    )
                    if (!subscribed) {
                        logInfo("GATT setCharacteristicNotification returned false for ${connection.macAddress}: handle=${operation.handle}")
                        false
                    } else {
                        writeCccd(connection, operation.clientConfigDescriptor, cccdValue)
                    }
                }

                is PendingOperation.NotifyHandle -> {
                    val characteristic = resolveCharacteristicForQueuedNotify(connection, operation) ?: return
                    val clientConfigDescriptor = characteristic.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG_UUID)
                    if (clientConfigDescriptor == null) {
                        failOperation(connection, operation.handle, ERROR_INVALID_HANDLE)
                        return
                    }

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
                    } else {
                        writeCccd(connection, clientConfigDescriptor, cccdValue)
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

        if (operation is PendingOperation.WriteCharacteristic && !operation.withResponse) {
            emit(Event.GattWrite(connection.address, operation.handle))
            completeOperation(connection)
        }
        if (cccdWriteSkipped && operation is PendingOperation.WriteDescriptor) {
            emit(Event.GattWrite(connection.address, operation.handle))
            completeOperation(connection)
        }
    }

    private fun completeOperation(connection: Connection) {
        connection.inFlightOperation = null
        if (connection.rediscoverServicesWhenIdle && connection.pendingOperations.none { it is PendingOperation.DiscoverServices }) {
            connection.rediscoverServicesWhenIdle = false
            requestServiceDiscovery(connection, "post-bond rediscovery")
            return
        }
        pumpOperationQueue(connection)
    }

    private fun failOperation(connection: Connection, handle: Int, error: Int) {
        val failedOperation = connection.inFlightOperation
        connection.inFlightOperation = null
        if (failedOperation is PendingOperation.DiscoverServices && connection.emitPairingSuccessAfterDiscovery) {
            connection.emitPairingSuccessAfterDiscovery = false
            emit(Event.DevicePairing(address = connection.address, paired = false, error = error))
            logInfo("GATT pair follow-up discovery failed for ${connection.macAddress}: error=$error")
        }
        if (failedOperation is PendingOperation.DiscoverServices && !connection.readyGate.isReady) {
            logInfo(
                "GATT connection setup failed for ${connection.macAddress} " +
                    "during service discovery: error=$error",
            )
            closeConnection(connection, error)
            return
        }
        emit(Event.GattError(connection.address, handle, error))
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
                connection.inFlightOperation = null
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

    private fun connectDevice(address: Long, serviceCachePolicy: GattServiceCachePolicy) {
        // Many phones fail to connect while scanning (status 133, or 147 after 5 s), so the scan pauses first.
        if (scanPausedForConnect == null && connections[address]?.state != ConnectionState.CONNECTED) {
            val pauseToken = onPauseScanning?.invoke()
            if (pauseToken?.wasRunning == true) {
                scanPausedForConnect = pauseToken
                logInfo("GATT connect: scan stopped for $SCAN_PAUSE_BEFORE_CONNECT_MS ms before connecting")
                mainHandler.postDelayed(
                    {
                        startConnection(address, serviceCachePolicy)
                        resumeScanIfNoneConnecting()
                    },
                    SCAN_PAUSE_BEFORE_CONNECT_MS,
                )
                return
            }
        }
        startConnection(address, serviceCachePolicy)
    }

    private fun startConnection(address: Long, serviceCachePolicy: GattServiceCachePolicy, autoConnect: Boolean = false) {
        if (!hasConnectPermission()) {
            emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_PERMISSION_DENIED))
            return
        }

        val localAdapter = adapter
        if (localAdapter == null || !localAdapter.isEnabled) {
            emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_NOT_CONNECTED))
            return
        }

        val existing = connections[address]
        if (existing != null) {
            if (existing.state == ConnectionState.CONNECTED) {
                if (existing.readyGate.isReady) {
                    emitConnectionReady(existing)
                } else {
                    logInfo(
                        "GATT connect request for ${existing.macAddress} arrived while the service table is pending",
                    )
                }
                return
            }
            logInfo(
                "GATT connect request for ${existing.macAddress} arrived while state=${existing.state.name.lowercase()}; " +
                    "closing stale connection before retry",
            )
            closeConnection(existing, ERROR_OPERATION_FAILED)
        }

        if (connections.size >= maxConnections) {
            emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_NO_RESOURCES))
            return
        }

        val macAddress = ProxyIdentity.longToMac(address)
        val cacheModeLabel = serviceCachePolicy.logLabel
        val lastSeen = lastSeenDevice(macAddress)
        val device = runCatching { lastSeen ?: remoteLeDevice(localAdapter, macAddress) }
            .getOrElse {
                emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_INVALID_HANDLE))
                return
            }
        logInfo("GATT connect request for $macAddress: cache_mode=$cacheModeLabel scanned=${lastSeen != null} auto_connect=$autoConnect")

        val callback = createGattCallback(address)
        val gatt = try {
            device.connectGattCompat(callback, autoConnect)
        } catch (securityException: SecurityException) {
            emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_PERMISSION_DENIED))
            onError("Connection permission denied for $macAddress: ${securityException.message}")
            return
        } catch (throwable: Throwable) {
            onError("Failed to connect to $macAddress: ${throwable.message}")
            emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_OPERATION_FAILED))
            return
        }

        if (gatt == null) {
            emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_OPERATION_FAILED))
            return
        }

        connections[address] = Connection(
            address = address,
            macAddress = macAddress,
            gatt = gatt,
            serviceCachePolicy = serviceCachePolicy,
            state = ConnectionState.CONNECTING,
            mtu = DEFAULT_MTU,
            disconnectWatchdog = DisconnectWatchdog(
                timeoutMs = DISCONNECT_TIMEOUT_MS,
                postDelayed = { callback, delayMs -> mainHandler.postDelayed(callback, delayMs) },
                removeCallback = mainHandler::removeCallbacks,
            ),
            lastOfferedHandleTable = offeredHandleTables[address],
        )
        scheduleConnectTimeout(connections.getValue(address))
        updateAllocatedSnapshot()
        emitConnectionsChanged()
    }

    private fun disconnectDevice(address: Long) {
        val connection = connections[address]
        if (connection == null) {
            emit(Event.DeviceConnection(address = address, connected = false, mtu = 0, error = ERROR_NOT_CONNECTED))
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
        connections.remove(connection.address)
        updateAllocatedSnapshot()

        cancelConnectionTimeouts(connection)
        closeGattQuietly(connection.gatt, connection.macAddress)

        connection.inFlightOperation = null
        connection.pendingOperations.clear()

        if (connection.emitPairingSuccessAfterDiscovery) {
            connection.emitPairingSuccessAfterDiscovery = false
            emit(Event.DevicePairing(address = connection.address, paired = false, error = error))
        }

        emit(Event.DeviceConnection(address = connection.address, connected = false, mtu = 0, error = error))
        emitConnectionsChanged()
        resumeScanIfNoneConnecting()
    }

    private fun cancelConnectionTimeouts(connection: Connection) {
        cancelConnectTimeout(connection)
        connection.disconnectWatchdog.cancel()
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
            connection.pendingOperations.clear()
            logInfo("GATT dropped $queuedCount queued operation(s) for ${connection.macAddress} after bond completion")
        }

        connection.serviceRefreshRequired = true
        connection.discardNextServiceDiscoveryResult = false
        clearServiceCache(connection)

        if (connection.inFlightOperation is PendingOperation.DiscoverServices) {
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
                "emit_services=${connection.emitServicesAfterMtu}",
        )
        if (connection.emitServicesAfterMtu && connection.servicesLoaded && !connection.serviceRefreshRequired) {
            logInfo("GATT emitting deferred services for ${connection.macAddress} after initial MTU gate opened")
            emitServices(connection)
        }
        pumpOperationQueue(connection)
    }

    private fun emitConnectionReady(connection: Connection) {
        cancelConnectTimeout(connection)
        emit(
            Event.DeviceConnection(
                address = connection.address,
                connected = true,
                mtu = connection.mtu,
                error = 0,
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

    // Android often fails a first connection with status 133. Retry after a pause; the last try uses autoConnect,
    // which waits for the device to advertise.
    private fun retryConnection(connection: Connection, attempt: Int) {
        val autoConnect = attempt == MAX_CONNECT_RETRIES
        logInfo(
            "GATT connect to ${connection.macAddress} failed with status 133; retry $attempt of $MAX_CONNECT_RETRIES" +
                if (autoConnect) " with autoConnect" else "",
        )
        connectRetries[connection.address] = attempt
        cancelConnectTimeout(connection)
        connections.remove(connection.address)
        closeGattQuietly(connection.gatt, "retry ${connection.macAddress}")
        mainHandler.postDelayed(
            {
                startConnection(connection.address, connection.serviceCachePolicy, autoConnect)
                resumeScanIfNoneConnecting()
            },
            CONNECT_RETRY_DELAY_MS,
        )
    }

    private fun resumeScanIfNoneConnecting() {
        val pauseToken = scanPausedForConnect ?: return
        if (connections.values.any { it.state == ConnectionState.CONNECTING }) return
        scanPausedForConnect = null
        onResumeScanning(pauseToken)
    }

    // getRemoteDevice() assumes a public address. A random static one (top two bits 11) needs ADDRESS_TYPE_RANDOM.
    private fun remoteLeDevice(adapter: BluetoothAdapter, macAddress: String): BluetoothDevice {
        val randomStatic = (macAddress.substring(0, 2).toInt(16) and 0xC0) == 0xC0
        return if (randomStatic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            adapter.getRemoteLeDevice(macAddress, BluetoothDevice.ADDRESS_TYPE_RANDOM)
        } else {
            adapter.getRemoteDevice(macAddress)
        }
    }

    private fun writeCccd(connection: Connection, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
        connection.cccdValues[descriptor] = value.copyOf()
        return writeDescriptorCompat(gatt = connection.gatt, descriptor = descriptor, data = value)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun BluetoothDevice.connectGattCompat(
        callback: BluetoothGattCallback,
        autoConnect: Boolean = false,
    ): BluetoothGatt? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
        } else {
            connectGatt(context, autoConnect, callback)
        }

    private fun createGattCallback(address: Long): BluetoothGattCallback {
        return object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                runOnMain {
                    val connection = connections[address]
                    if (connection == null || connection.gatt != gatt) {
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
                        connectRetries.remove(address)
                        connection.state = ConnectionState.CONNECTED
                        resumeScanIfNoneConnecting()
                        logInfo("GATT connected to ${connection.macAddress}; requesting MTU $REQUESTED_MTU")
                        if (!hasConnectPermission()) {
                            closeConnection(connection, ERROR_PERMISSION_DENIED)
                            return@runOnMain
                        }
                        try {
                            beginInitialMtuNegotiation(connection)
                            emit(Event.DeviceLinkConnected(address = connection.address))
                            val mtuRequestStarted = gatt.requestMtu(REQUESTED_MTU)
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
                        val retries = connectRetries[address] ?: 0
                        if (status == GATT_ERROR && connection.state == ConnectionState.CONNECTING && retries < MAX_CONNECT_RETRIES) {
                            retryConnection(connection, retries + 1)
                            return@runOnMain
                        }
                        connectRetries.remove(address)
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

                    val inFlight = connection.inFlightOperation
                    if (inFlight !is PendingOperation.DiscoverServices) {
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
                    if (connection.discardNextServiceDiscoveryResult) {
                        connection.discardNextServiceDiscoveryResult = false
                        logInfo("GATT discarded pre-bond discovery result for ${connection.macAddress}")
                        completeOperation(connection)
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
                    if (connection.emitPairingSuccessAfterDiscovery) {
                        connection.emitPairingSuccessAfterDiscovery = false
                        emit(Event.DevicePairing(address = address, paired = true, error = 0))
                        logInfo("GATT services ready after pair for ${connection.macAddress}")
                    }
                    if (connection.emitServicesAfterDiscovery) {
                        connection.emitServicesAfterDiscovery = false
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
            ) {
                handleCharacteristicRead(gatt, characteristicValueLegacy(characteristic), status)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                handleCharacteristicRead(gatt, value, status)
            }

            @Deprecated("Used for the legacy callback on API 21–32.")
            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                handleDescriptorRead(gatt, descriptorValueLegacy(descriptor), status)
            }

            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
                value: ByteArray,
            ) {
                handleDescriptorRead(gatt, value, status)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                ignoredCharacteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt != gatt) {
                        return@runOnMain
                    }

                    val inFlight = connection.inFlightOperation as? PendingOperation.WriteCharacteristic ?: return@runOnMain
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        emit(Event.GattWrite(address = address, handle = inFlight.handle))
                        completeOperation(connection)
                    } else {
                        failOperation(connection, inFlight.handle, status)
                    }
                }
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                ignoredDescriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt != gatt) {
                        return@runOnMain
                    }

                    when (val inFlight = connection.inFlightOperation) {
                        is PendingOperation.WriteDescriptor -> {
                            if (status == BluetoothGatt.GATT_SUCCESS) {
                                emit(Event.GattWrite(address = address, handle = inFlight.handle))
                                completeOperation(connection)
                            } else {
                                failOperation(connection, inFlight.handle, status)
                            }
                        }

                        is PendingOperation.Notify -> {
                            if (status == BluetoothGatt.GATT_SUCCESS) {
                                logInfo("GATT notify descriptor write complete for ${connection.macAddress}: handle=${inFlight.handle}")
                                emit(Event.GattNotify(address = address, handle = inFlight.handle))
                                completeOperation(connection)
                            } else {
                                logInfo(
                                    "GATT notify descriptor write failed for ${connection.macAddress}: " +
                                        "handle=${inFlight.handle}, status=$status",
                                )
                                failOperation(connection, inFlight.handle, status)
                            }
                        }

                        is PendingOperation.NotifyHandle -> {
                            if (status == BluetoothGatt.GATT_SUCCESS) {
                                logInfo("GATT notify descriptor write complete for ${connection.macAddress}: handle=${inFlight.handle}")
                                emit(Event.GattNotify(address = address, handle = inFlight.handle))
                                completeOperation(connection)
                            } else {
                                logInfo(
                                    "GATT notify descriptor write failed for ${connection.macAddress}: " +
                                        "handle=${inFlight.handle}, status=$status",
                                )
                                failOperation(connection, inFlight.handle, status)
                            }
                        }

                        else -> Unit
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

            private fun handleCharacteristicRead(
                gatt: BluetoothGatt,
                value: ByteArray,
                status: Int,
            ) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt != gatt) {
                        return@runOnMain
                    }

                    val inFlight = connection.inFlightOperation as? PendingOperation.ReadCharacteristic ?: return@runOnMain
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        emit(
                            Event.GattRead(
                                address = address,
                                handle = inFlight.handle,
                                data = value.copyOf(),
                            )
                        )
                        completeOperation(connection)
                    } else {
                        failOperation(connection, inFlight.handle, status)
                    }
                }
            }

            private fun handleDescriptorRead(
                gatt: BluetoothGatt,
                value: ByteArray,
                status: Int,
            ) {
                runOnMain {
                    val connection = connections[address] ?: return@runOnMain
                    if (connection.gatt != gatt) {
                        return@runOnMain
                    }

                    val inFlight = connection.inFlightOperation as? PendingOperation.ReadDescriptor ?: return@runOnMain
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        emit(
                            Event.GattRead(
                                address = address,
                                handle = inFlight.handle,
                                data = value.copyOf(),
                            )
                        )
                        completeOperation(connection)
                    } else {
                        failOperation(connection, inFlight.handle, status)
                    }
                }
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

                    emit(
                        Event.GattNotifyData(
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

    private fun resolveDevice(adapter: BluetoothAdapter, address: Long): BluetoothDevice? {
        if (!hasConnectPermission()) {
            return null
        }
        val macAddress = ProxyIdentity.longToMac(address)
        return runCatching { lastSeenDevice(macAddress) ?: remoteLeDevice(adapter, macAddress) }.getOrNull()
    }

    private fun registerBondReceiverIfNeeded() {
        if (bondReceiverRegistered) {
            return
        }

        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        ContextCompat.registerReceiver(context, bondStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        bondReceiverRegistered = true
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
        val action = pendingBondActions[address] ?: return

        when (action) {
            BondAction.PAIR -> {
                if (bondState == BluetoothDevice.BOND_BONDED) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    val connection = connections[address]
                    if (connection != null && connection.state == ConnectionState.CONNECTED) {
                        connection.emitPairingSuccessAfterDiscovery = true
                        logInfo("GATT bond state changed for ${connection.macAddress}: ${bondStateLabel(previousBondState)} -> ${bondStateLabel(bondState)}")
                        preparePostBondServiceRefresh(connection)
                    } else {
                        emit(Event.DevicePairing(address = address, paired = true, error = 0))
                    }
                } else if (bondState == BluetoothDevice.BOND_NONE && previousBondState == BluetoothDevice.BOND_BONDING) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    emit(Event.DevicePairing(address = address, paired = false, error = ERROR_OPERATION_FAILED))
                }
            }

            BondAction.UNPAIR -> {
                if (bondState == BluetoothDevice.BOND_NONE) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    emit(Event.DeviceUnpairing(address = address, success = true, error = 0))
                } else if (bondState == BluetoothDevice.BOND_BONDED && previousBondState == BluetoothDevice.BOND_BONDED) {
                    pendingBondActions.remove(address)
                    clearBondTimeout(address)
                    emit(Event.DeviceUnpairing(address = address, success = false, error = ERROR_OPERATION_FAILED))
                }
            }
        }
    }

    private fun scheduleBondTimeout(address: Long, action: BondAction) {
        clearBondTimeout(address)
        val timeout = Runnable {
            runOnMain {
                if (pendingBondActions.remove(address) == null) {
                    return@runOnMain
                }
                clearBondTimeout(address)
                when (action) {
                    BondAction.PAIR -> emit(Event.DevicePairing(address = address, paired = false, error = ERROR_OPERATION_FAILED))
                    BondAction.UNPAIR -> emit(Event.DeviceUnpairing(address = address, success = false, error = ERROR_OPERATION_FAILED))
                }
            }
        }
        pendingBondTimeouts[address] = timeout
        mainHandler.postDelayed(timeout, BOND_TIMEOUT_MS)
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

    private fun resolveCharacteristicHandle(
        connection: Connection,
        characteristic: BluetoothGattCharacteristic,
    ): Int? {
        connection.characteristicHandlesByCharacteristic[characteristic]?.let { return it }

        val resolved = connection.characteristicsByHandle.entries.firstOrNull { (_, cached) ->
            cached === characteristic ||
                (cached.uuid == characteristic.uuid && cached.instanceId == characteristic.instanceId)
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

    private fun finishClearCacheSession(address: Long, success: Boolean, error: Int) {
        val session = pendingClearCacheSessions.remove(address) ?: return
        session.timeout?.let(mainHandler::removeCallbacks)

        disconnectGattQuietly(session.gatt, "clear-cache $address")
        closeGattQuietly(session.gatt, "clear-cache $address")

        if (!session.completed) {
            emit(Event.DeviceClearCache(address = address, success = success, error = error))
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
        private const val GATT_ERROR = 133
        private const val MAX_CONNECT_RETRIES = 2
        private const val CONNECT_RETRY_DELAY_MS = 1_000L
        private const val SCAN_PAUSE_BEFORE_CONNECT_MS = 500L
        private const val MAX_OFFERED_HANDLE_TABLES = 256
        private const val DEFAULT_MTU = 23
        private const val REQUESTED_MTU = 517
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val SERVICE_SETUP_TIMEOUT_MS = 30_000L
        private const val DISCONNECT_TIMEOUT_MS = 10_000L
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
