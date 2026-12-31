package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

class EspHomeApiServer(
    private val context: Context,
    private val settings: ProxySettings,
    private val macAddress: String,
    private val scannerEngine: BluetoothScanEngine,
    private val isVerboseGattNotifyDataLoggingEnabled: () -> Boolean = { false },
    private val onAdvertisementMatchedFilters: (RawAdvertisement) -> Unit = {},
    private val onError: (String) -> Unit,
    private val onLog: (String) -> Unit = {},
) {
    private val noisePsk = decodeNoisePsk(settings.espHomeApiEncryptionKey)
    private val compiledAdvertisementFilters = compileAdvertisementFilters(settings.advertisementFilters)
    private val autoPairMacsSet = settings.managedTargetDevices.filter { it.enableAutoPair }.map { it.macAddress.uppercase() }.toSet()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private var acceptJob: Job? = null
    private var advertisementFlushJob: Job? = null
    private var bleAdvEventJob: Job? = null

    // Raw advertisements awaiting ble_adv processing, handed off the main thread. Bounded so a
    // burst of advertising traffic cannot grow unboundedly; oldest is dropped under pressure.
    private val bleAdvEvents = Channel<Pair<Long, ByteArray>>(
        capacity = BLE_ADV_EVENT_QUEUE_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private var serverSocket: ServerSocket? = null

    private val clientsLock = Any()
    private val clients = mutableSetOf<ClientSession>()
    private val pendingClients = EspHomePendingClients(SystemClock::elapsedRealtime)
    private val flushLock = Any()
    private val pendingAdvertisementsLock = Any()
    private val pendingAdvertisements = java.util.LinkedHashMap<Long, RawAdvertisement>()
    private val lastObservedAtByFingerprint = java.util.LinkedHashMap<RawAdvertisement, Long>()
    private val dedupLock = Any()
    private val lastForwardedAdvertisementStateByAddress = HashMap<Long, DedupState>()
    private val discoveryThrottleLock = Any()
    private val discoveryThrottleStateByAddress = HashMap<Long, DiscoveryThrottleState>()
    private val immediateFlushScheduled = AtomicBoolean(false)

    private val bleAdvFeatureGate = BleAdvFeatureGate(settings.bleAdvProxyEnabled)
    private val bleAdvRuntime = bleAdvFeatureGate.createRuntime {
        BleAdvRuntime(
            advertiser = BleAdvertiseManager(
                context = context,
                onError = onError,
                onLog = { message -> log("ble_adv: $message") },
                onPauseScanning = scannerEngine::pauseScanning,
                onResumeScanning = ::resumeScanning,
            ),
            receiver = BleAdvProxyManager(
                onLog = { message -> log("ble_adv: $message") },
            ),
        )
    }

    // Preserve callback order, especially when the same address reconnects during teardown.
    private val gattDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val gattManager = BluetoothGattProxyManager(
        context = context,
        maxConnections = MAX_CONNECTION_SLOTS,
        lastSeenDevice = scannerEngine::lastSeenDevice,
        onPauseScanning = scannerEngine::pauseScanning,
        onResumeScanning = ::resumeScanning,
        onEvent = { event ->
            scope.launch(gattDispatcher) {
                handleGattEvent(event)
            }
        },
        onError = onError,
        onInfo = { message ->
            if (!message.startsWith("GATT notify data") || isVerboseGattNotifyDataLoggingEnabled()) {
                log("GATT info: $message")
            }
        },
    )

    private val scannerModes = ScannerModePolicy<ClientSession>(settings.scannerMode)

    @Volatile
    private var scannerState: RuntimeScannerState = RuntimeScannerState.IDLE
    @Volatile
    private var forwardedAdvertisements: Long = 0
    @Volatile
    private var receivedAdvertisements: Long = 0
    @Volatile
    private var droppedAdvertisements: Long = 0
    @Volatile
    private var deduplicatedAdvertisements: Long = 0
    @Volatile
    private var filteredAdvertisements: Long = 0
    @Volatile
    private var discoveryThrottledAdvertisements: Long = 0
    @Volatile
    private var immediateFlushTriggers: Long = 0
    @Volatile
    private var lastAdvertisementReceivedAtMs: Long = 0
    @Volatile
    private var lastScannerRunningAtMs: Long = 0
    @Volatile
    private var lastScannerRecoveryAtMs: Long = 0
    @Volatile
    private var lastReceiveRateSampleAtMs: Long = 0
    @Volatile
    private var lastReceiveRateSampleCount: Long = 0
    @Volatile
    private var peakReceiveRatePerSecond: Double = 0.0
    @Volatile
    private var lowRateConsecutiveChecks: Int = 0

    fun start(): Int {
        check(!closed.get()) { "API server has already been stopped" }
        if (serverSocket != null) {
            return serverSocket?.localPort ?: settings.apiPort
        }
        resetAdvertisementRuntimeState()
        scannerEngine.setMode(settings.scannerMode)

        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress("0.0.0.0", settings.apiPort))
        serverSocket = socket

        acceptJob = scope.launch {
            acceptLoop(socket)
        }
        // A lost VPN route can leave a TCP write blocked while BLE reception
        // stays healthy. Run independently of both socket I/O and the scan watchdog.
        scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(5_000L)
                expireStalledClients()
            }
        }
        advertisementFlushJob = scope.launch {
            val flushInterval = settings.advertisementFlushIntervalMs.milliseconds
            while (isActive) {
                delay(flushInterval)
                flushPendingAdvertisements()
            }
        }
        if (bleAdvRuntime != null) {
            bleAdvEventJob = scope.launch {
                for ((address, data) in bleAdvEvents) {
                    processRawAdvertisement(address, data)
                }
            }
        }

        val filterSummary = if (compiledAdvertisementFilters.isEmpty()) {
            "allow-all"
        } else {
            "${compiledAdvertisementFilters.size} rule(s)"
        }
        log(
            "API server started (port=${socket.localPort}, encryption=${if (noisePsk != null) "on" else "off"}, filters=$filterSummary, discovery_throttle=${settings.advertisementDiscoveryThrottleIntervalMs}ms, rediscovery=${DISCOVERY_REDISCOVERY_WINDOW_MS}ms, low_rate_checks=${settings.scannerLowRateConsecutiveChecks}, ble_adv=${if (bleAdvRuntime != null) "on" else "off"})",
        )
        return socket.localPort
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        log("API server stopping")
        acceptJob?.cancel()
        advertisementFlushJob?.cancel()
        bleAdvEventJob?.cancel()
        bleAdvEvents.close()
        val socket = serverSocket
        serverSocket = null
        acceptJob = null
        advertisementFlushJob = null
        bleAdvEventJob = null
        scope.cancel()
        runCatching { socket?.close() }
        pendingClients.shutdown()
        resetAdvertisementRuntimeState()

        val sessions = synchronized(clientsLock) {
            val snapshot = clients.toList()
            clients.clear()
            ProxyRuntimeState.setClientCount(0)
            snapshot
        }

        sessions.forEach { it.closeQuietly() }
        gattManager.stop()
        bleAdvRuntime?.advertiser?.shutdown()
        log("API server stopped")
    }

    internal fun onBluetoothStateChanged(enabled: Boolean) {
        if (closed.get()) return
        if (enabled) {
            scannerEngine.retryIfAvailable()
        } else {
            scannerEngine.onBluetoothDisabled()
            gattManager.onBluetoothDisabled()
        }
    }

    fun publishAdvertisement(advertisement: RawAdvertisement) {
        if (closed.get()) return
        queueRawAdvertisement(advertisement)
        lastAdvertisementReceivedAtMs = SystemClock.elapsedRealtime()
        receivedAdvertisements += 1
        if (receivedAdvertisements == 1L || receivedAdvertisements % 1000L == 0L) {
            val stats = pendingQueueStats()
            log(
                "Received BLE advertisements: $receivedAdvertisements " +
                    "(pending=${stats.pendingSize}/${stats.pendingCapacity} ${stats.pendingUtilizationPercent}%, " +
                    "observed_fingerprints=${stats.observedFingerprintCount})",
            )
        }

        if (!matchesConfiguredAdvertisementFilters(advertisement)) {
            filteredAdvertisements += 1
            if (filteredAdvertisements == 1L || filteredAdvertisements % 500L == 0L) {
                val stats = pendingQueueStats()
                log(
                    "Filtered BLE advertisements by rules: $filteredAdvertisements " +
                        "(pending=${stats.pendingSize}/${stats.pendingCapacity} ${stats.pendingUtilizationPercent}%, " +
                        "observed_fingerprints=${stats.observedFingerprintCount})",
                )
            }
            return
        }
        if (compiledAdvertisementFilters.isNotEmpty()) {
            onAdvertisementMatchedFilters(advertisement)
        }

        var shouldLogDropCount = false
        val now = SystemClock.elapsedRealtime()
        val (currentDropCount, shouldFlushImmediately) = synchronized(pendingAdvertisementsLock) {
            val fingerprint = advertisement.fingerprint()
            val lastObservedAt = lastObservedAtByFingerprint.remove(fingerprint)
            val unseenForRediscoveryWindow = lastObservedAt == null || now - lastObservedAt >= DISCOVERY_REDISCOVERY_WINDOW_MS
            lastObservedAtByFingerprint[fingerprint] = now
            while (lastObservedAtByFingerprint.size > MAX_DISCOVERY_OBSERVATION_ENTRIES) {
                val oldestObservedKey = lastObservedAtByFingerprint.entries.firstOrNull()?.key ?: break
                lastObservedAtByFingerprint.remove(oldestObservedKey)
            }

            val dropped = enqueuePendingAdvertisementLocked(advertisement)
            if (dropped) {
                droppedAdvertisements += 1
                shouldLogDropCount = droppedAdvertisements == 1L || droppedAdvertisements % 500L == 0L
            }

            droppedAdvertisements to unseenForRediscoveryWindow
        }
        if (shouldLogDropCount) {
            val stats = pendingQueueStats()
            log(
                "Dropped BLE advertisements due to backlog: $currentDropCount " +
                    "(pending=${stats.pendingSize}/${stats.pendingCapacity} ${stats.pendingUtilizationPercent}%, " +
                    "observed_fingerprints=${stats.observedFingerprintCount})",
            )
        }

        if (shouldFlushImmediately && immediateFlushScheduled.compareAndSet(false, true)) {
            immediateFlushTriggers += 1
            if (immediateFlushTriggers == 1L || immediateFlushTriggers % 100L == 0L) {
                log("Immediate flush triggered for new/rediscovered address: $immediateFlushTriggers")
            }
            scope.launch {
                try {
                    flushPendingAdvertisements()
                } finally {
                    immediateFlushScheduled.set(false)
                }
            }
        }
    }

    fun recoverScannerIfStalled(maxSilenceMs: Long = DEFAULT_SCANNER_STALL_TIMEOUT_MS): Boolean = synchronized(scannerEngine) {
        if (closed.get()) return false
        val hasAdvertisementSubscribers = synchronized(clientsLock) { clients.any { it.subscribedAdvertisements } }
        if (!hasAdvertisementSubscribers) {
            resetReceiveRateTracking()
            return false
        }

        if (scannerState != RuntimeScannerState.RUNNING) {
            resetReceiveRateTracking()
            return scannerState == RuntimeScannerState.FAILED && scannerEngine.retryIfAvailable()
        }

        val now = SystemClock.elapsedRealtime()
        val profile = scannerEngine.currentProfile()
        val silenceTimeoutMs = profile.silenceTimeoutMs(maxSilenceMs)
        val lastReceivedAt = lastAdvertisementReceivedAtMs
        if (lastReceivedAt <= 0L) {
            val scannerRunningSince = lastScannerRunningAtMs
            if (scannerRunningSince <= 0L) {
                return false
            }

            val noResultDurationMs = now - scannerRunningSince
            if (noResultDurationMs >= silenceTimeoutMs) {
                val reason = "No BLE advertisements observed for ${noResultDurationMs}ms after scanner entered running state"
                return restartScannerForRecovery(reason, now)
            }
            return false
        }

        val silenceMs = now - lastReceivedAt
        if (silenceMs >= silenceTimeoutMs) {
            val reason = "No BLE advertisements for ${silenceMs}ms while clients are subscribed"
            return restartScannerForRecovery(reason, now)
        }

        // A burst from a single target is not a baseline for the whole neighborhood.
        if (profile == ScanProfile.LOCKED_TARGETED) return false
        val lowRateReason = evaluateLowRateScannerHealth(now)
        lowRateReason != null && restartScannerForRecovery(lowRateReason, now)
    }

    fun onScannerStateChanged(state: RuntimeScannerState) {
        if (closed.get()) return
        scannerState = state
        if (state == RuntimeScannerState.RUNNING) {
            lastScannerRunningAtMs = SystemClock.elapsedRealtime()
            // A locked scan may see only one sensor. Start a new silence window and
            // avoid comparing its packet rate with the previous broad scan.
            lastAdvertisementReceivedAtMs = 0L
            resetReceiveRateTracking(lastScannerRunningAtMs)
        } else if (state == RuntimeScannerState.IDLE ||
            state == RuntimeScannerState.STOPPED ||
            state == RuntimeScannerState.FAILED
        ) {
            lastScannerRunningAtMs = 0L
        }
        scope.launch {
            broadcastScannerState()
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (scope.isActive) {
            val clientSocket = runCatching { socket.accept() }
                .getOrElse {
                    if (scope.isActive) {
                        onError("Server accept loop failed: ${it.message}")
                    }
                    return
                }

            val clientJob = scope.launch {
                try {
                    handleClient(clientSocket)
                } finally {
                    runCatching { clientSocket.close() }
                }
            }
            clientJob.invokeOnCompletion {
                // Also closes sockets whose coroutine was canceled before its body started.
                runCatching { clientSocket.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        if (closed.get() || !pendingClients.begin(socket)) {
            runCatching { socket.close() }
            return
        }
        val remoteAddress = socket.inetAddress?.hostAddress ?: socket.remoteSocketAddress.toString()

        val session = runCatching {
            socket.tcpNoDelay = true
            val input = socket.inputStream
            val output = socket.outputStream

            val transport: EspHomeTransport = if (noisePsk != null) {
                EspHomeNoiseTransport(
                    input = input,
                    output = output,
                    nodeName = settings.nodeName,
                    macAddress = macAddress,
                    preSharedKey = noisePsk,
                )
            } else {
                EspHomePlaintextTransport(input, output)
            }

            ClientSession(
                socket = socket,
                transport = transport,
                remoteAddress = remoteAddress,
            )
        }.getOrElse { error ->
            if (error is EspHomeNoiseTransport.PlaintextProbeException) {
                log("Rejected plaintext probe from $remoteAddress on encrypted API")
                // Hint plaintext clients that this endpoint requires Noise encryption.
                runCatching {
                    socket.outputStream.write(REQUIRES_ENCRYPTION_HINT_FRAME)
                    socket.outputStream.flush()
                }
            }
            runCatching { socket.close() }
            pendingClients.finish(socket)
            if (error !is IOException) {
                onError("Client session setup failed: ${error.message}")
            }
            return
        }

        var lastInboundType: Int? = null
        var registered = false
        try {
            while (scope.isActive) {
                val frame = session.transport.readFrame()
                if (frame == null) {
                    log(
                        "Client $remoteAddress closed stream (last=${messageTypeName(lastInboundType)})",
                    )
                    break
                }
                lastInboundType = frame.typeId
                // Noise (when configured) and Hello precede capabilities and Bluetooth commands.
                // A pre-setup ping or identity probe must not disable the setup deadline.
                if (!registered) {
                    when (frame.typeId) {
                        EspHomeMessageType.HELLO_REQUEST,
                        EspHomeMessageType.PING_REQUEST,
                        EspHomeMessageType.DEVICE_INFO_REQUEST,
                        EspHomeMessageType.DISCONNECT_REQUEST,
                        -> if (!handleFrame(session, frame)) return
                        else -> return
                    }
                    if (frame.typeId != EspHomeMessageType.HELLO_REQUEST) continue
                    if (!pendingClients.finish(socket) || !registerClient(session)) return
                    registered = true
                    session.keepalive.receivedFrame()
                    log("Client connected: $remoteAddress")
                    continue
                }
                session.keepalive.receivedFrame()
                val keepOpen = handleFrame(session, frame)
                if (!keepOpen) {
                    log(
                        "Closing client $remoteAddress after ${messageTypeName(frame.typeId)}",
                    )
                    break
                }
            }
        } catch (e: IOException) {
            log(
                "Client $remoteAddress IO disconnect: ${e.message ?: e.javaClass.simpleName} " +
                    "(last=${messageTypeName(lastInboundType)})",
            )
        } catch (e: Exception) {
            onError(
                "Client session failed (${messageTypeName(lastInboundType)}): ${e.message}",
            )
        } finally {
            if (!registered) pendingClients.finish(socket)
            unregisterClient(session)
            session.closeQuietly()
            log("Client disconnected: $remoteAddress")
        }
    }

    private fun registerClient(session: ClientSession): Boolean {
        val count = synchronized(clientsLock) {
            if (closed.get()) return false
            clients.add(session)
            ProxyRuntimeState.setClientCount(clients.size)
            clients.size
        }
        log("Clients now: $count")
        return true
    }

    private fun expireStalledClients() {
        pendingClients.expireStalled()
        val sessions = synchronized(clientsLock) { clients.toList() }
        for (session in sessions) {
            val stalledWrite = session.writer.expireStalledWrite()
            if (!stalledWrite) {
                when (session.keepalive.poll()) {
                    EspHomeKeepalive.Action.NONE -> continue
                    EspHomeKeepalive.Action.PING -> {
                        // Never block the watchdog on the socket it monitors.
                        scope.launch { sendToSession(session, EspHomeMessageType.PING_REQUEST, EMPTY_PAYLOAD) }
                        continue
                    }
                    EspHomeKeepalive.Action.CLOSE -> Unit
                }
            }
            session.closeQuietly()
            val reason = if (stalledWrite) "a stalled ESPHome write" else "an unanswered ESPHome ping"
            log("Closed ${session.remoteAddress} after $reason")
            unregisterClient(session)
        }
    }

    private fun unregisterClient(session: ClientSession) {
        var lastSubscriberLeft = false
        val count = synchronized(clientsLock) {
            // Read, write and timeout paths can all observe the same disconnect.
            if (!clients.remove(session)) return
            if (session.subscribedAdvertisements && clients.none { it.subscribedAdvertisements }) {
                lastSubscriberLeft = true
            }
            ProxyRuntimeState.setClientCount(clients.size)
            clients.size
        }

        gattManager.releaseClient(session.gattClient, disconnected = true)
        if (lastSubscriberLeft) updateScannerSubscriptionState()
        updateScannerMode { disconnect(session) }
        log("Clients now: $count")
    }

    fun updateDefaultScannerMode(mode: ScannerMode) {
        updateScannerMode { defaultMode = mode }
    }

    private fun updateScannerMode(change: ScannerModePolicy<ClientSession>.() -> Unit): Boolean {
        synchronized(scannerModes) {
            if (closed.get()) return false
            val previousDefault = scannerModes.defaultMode
            scannerModes.change()
            val effective = scannerModes.effectiveMode
            if (effective != scannerEngine.currentMode()) {
                scannerEngine.setMode(effective)
            } else if (previousDefault == scannerModes.defaultMode) {
                return false
            }
        }
        // A saved default change still belongs on the wire during a client override.
        scope.launch { broadcastScannerState() }
        return true
    }

    private fun handleFrame(session: ClientSession, frame: EspHomeFrameCodec.Frame): Boolean {
        return !closed.get() && when (frame.typeId) {
            EspHomeMessageType.HELLO_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }

                session.send(
                    EspHomeMessageType.HELLO_RESPONSE,
                    EspHomeProtoCodec.encodeHelloResponse(
                        apiMajor = EspHomeCompatibility.API_VERSION_MAJOR,
                        apiMinor = EspHomeCompatibility.API_VERSION_MINOR,
                        serverInfo = EspHomeCompatibility.VERSION,
                        name = settings.nodeName,
                    ),
                )
                true
            }

            EspHomeMessageType.PING_REQUEST -> {
                session.send(EspHomeMessageType.PING_RESPONSE, EMPTY_PAYLOAD)
                true
            }

            EspHomeMessageType.DISCONNECT_REQUEST -> {
                session.send(EspHomeMessageType.DISCONNECT_RESPONSE, EMPTY_PAYLOAD)
                false
            }

            EspHomeMessageType.DEVICE_INFO_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }
                session.send(EspHomeMessageType.DEVICE_INFO_RESPONSE, buildDeviceInfoResponse())
                true
            }

            EspHomeMessageType.DEVICE_CAPABILITIES_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) return false
                session.send(
                    EspHomeMessageType.DEVICE_CAPABILITIES_RESPONSE,
                    EspHomeProtoCodec.encodeDeviceCapabilitiesResponse(bluetoothFeatureFlags, macAddress),
                )
                true
            }

            EspHomeMessageType.NOISE_ENCRYPTION_SET_KEY_REQUEST -> {
                // Keys are managed on the phone. As with a fixed key in ESPHome, reply
                // with success=false (the protobuf default) instead of leaving the client waiting.
                session.send(EspHomeMessageType.NOISE_ENCRYPTION_SET_KEY_RESPONSE, EMPTY_PAYLOAD)
                true
            }

            EspHomeMessageType.LIST_ENTITIES_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }
                if (bleAdvFeatureGate.exposesEntitiesAndServices) {
                    session.send(
                        EspHomeMessageType.LIST_ENTITIES_TEXT_SENSOR_RESPONSE,
                        EspHomeProtoCodec.encodeListEntitiesTextSensorResponse(
                            objectId = ADAPTER_NAME_OBJECT_ID,
                            key = ADAPTER_NAME_KEY,
                            name = ADAPTER_NAME_OBJECT_ID,
                        ),
                    )
                    for ((name, key, args) in BLE_ADV_SERVICES) {
                        session.send(
                            EspHomeMessageType.LIST_ENTITIES_SERVICES_RESPONSE,
                            EspHomeProtoCodec.encodeListEntitiesServicesResponse(
                                name = name,
                                key = key,
                                args = args,
                            ),
                        )
                    }
                }
                session.send(EspHomeMessageType.LIST_ENTITIES_DONE_RESPONSE, EMPTY_PAYLOAD)
                true
            }

            EspHomeMessageType.SUBSCRIBE_STATES_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }
                if (bleAdvFeatureGate.exposesEntitiesAndServices) {
                    session.send(
                        EspHomeMessageType.TEXT_SENSOR_STATE_RESPONSE,
                        EspHomeProtoCodec.encodeTextSensorStateResponse(ADAPTER_NAME_KEY, settings.nodeName),
                    )
                }
                true
            }

            EspHomeMessageType.SUBSCRIBE_HOMEASSISTANT_SERVICES_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }
                session.subscribedHomeassistantServices = true
                log("Client ${session.remoteAddress} subscribed Home Assistant services")
                true
            }

            EspHomeMessageType.EXECUTE_SERVICE_REQUEST -> {
                val request = EspHomeProtoCodec.parseExecuteServiceRequest(frame.payload) ?: return false
                val runtime = bleAdvRuntime
                if (runtime != null) {
                    handleExecuteService(runtime, request)
                } else {
                    log("Ignoring ExecuteServiceRequest (key=${request.key}); ble_adv proxy is disabled")
                }
                true
            }

            38, // SubscribeHomeAssistantStatesRequest
            -> EspHomeProtoCodec.canParse(frame.payload)

            EspHomeMessageType.SUBSCRIBE_BLUETOOTH_LE_ADVERTISEMENTS_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }

                session.subscribedAdvertisements = true
                log("Client ${session.remoteAddress} subscribed BLE advertisements")
                updateScannerSubscriptionState()
                sendConnectionsFree(session)
                sendScannerState(session)
                true
            }

            EspHomeMessageType.UNSUBSCRIBE_BLUETOOTH_LE_ADVERTISEMENTS_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }

                session.subscribedAdvertisements = false
                gattManager.releaseClient(session.gattClient, disconnected = false)
                log("Client ${session.remoteAddress} unsubscribed BLE advertisements")
                updateScannerSubscriptionState()
                sendScannerState(session)
                true
            }

            EspHomeMessageType.SUBSCRIBE_BLUETOOTH_CONNECTIONS_FREE_REQUEST -> {
                if (!EspHomeProtoCodec.canParse(frame.payload)) {
                    return false
                }

                session.subscribedConnectionsFree = true
                sendConnectionsFree(session)
                true
            }

            EspHomeMessageType.BLUETOOTH_SCANNER_SET_MODE_REQUEST -> {
                val mode = EspHomeProtoCodec.parseScannerMode(frame.payload) ?: return false
                log("Scanner mode set by client ${session.remoteAddress}: ${mode.name.lowercase()}")
                val changed = updateScannerMode {
                    if (synchronized(clientsLock) { session in clients }) setClientMode(session, mode)
                }
                if (!changed) broadcastScannerState()
                true
            }

            EspHomeMessageType.BLUETOOTH_SET_CONNECTION_PARAMS_REQUEST -> {
                val request = EspHomeProtoCodec.parseConnectionParamsRequest(frame.payload) ?: return false
                gattManager.handleSetConnectionParams(request) { error ->
                    scope.launch {
                        sendToSession(
                            session = session,
                            typeId = EspHomeMessageType.BLUETOOTH_SET_CONNECTION_PARAMS_RESPONSE,
                            payload = EspHomeProtoCodec.encodeConnectionParamsResponse(
                                address = request.address,
                                error = error,
                            ),
                        )
                    }
                }
                true
            }

            EspHomeMessageType.BLUETOOTH_DEVICE_REQUEST -> {
                val request = EspHomeProtoCodec.parseDeviceRequest(frame.payload) ?: return false
                gattManager.handleDeviceRequest(request, session.gattClient)
                true
            }

            EspHomeMessageType.BLUETOOTH_GATT_GET_SERVICES_REQUEST -> {
                val address = EspHomeProtoCodec.parseAddress(frame.payload) ?: return false
                gattManager.handleGetServices(address, session.gattClient)
                true
            }

            EspHomeMessageType.BLUETOOTH_GATT_READ_REQUEST -> {
                val request = EspHomeProtoCodec.parseAddressHandle(frame.payload) ?: return false
                gattManager.handleRead(request, session.gattClient)
                true
            }

            EspHomeMessageType.BLUETOOTH_GATT_WRITE_REQUEST -> {
                val request = EspHomeProtoCodec.parseGattWriteRequest(frame.payload) ?: return false
                gattManager.handleWrite(request, session.gattClient)
                true
            }

            EspHomeMessageType.BLUETOOTH_GATT_READ_DESCRIPTOR_REQUEST -> {
                val request = EspHomeProtoCodec.parseAddressHandle(frame.payload) ?: return false
                gattManager.handleReadDescriptor(request, session.gattClient)
                true
            }

            EspHomeMessageType.BLUETOOTH_GATT_WRITE_DESCRIPTOR_REQUEST -> {
                val request = EspHomeProtoCodec.parseGattWriteDescriptorRequest(frame.payload) ?: return false
                gattManager.handleWriteDescriptor(request, session.gattClient)
                true
            }

            EspHomeMessageType.BLUETOOTH_GATT_NOTIFY_REQUEST -> {
                val request = EspHomeProtoCodec.parseGattNotifyRequest(frame.payload) ?: return false
                gattManager.handleNotify(request, session.gattClient)
                true
            }

            else -> true
        }
    }

    private fun handleExecuteService(
        runtime: BleAdvRuntime,
        request: EspHomeProtoCodec.ExecuteServiceRequestMsg,
    ) {
        when (request.key) {
            SERVICE_SETUP_KEY -> {
                val ignDuration = request.args.getOrNull(0)?.float ?: 0f
                val ignoredCompanyIds = request.args.getOrNull(1)?.floatArray ?: emptyList()
                val ignoredMacs = request.args.getOrNull(2)?.stringArray ?: emptyList()
                runtime.receiver.handleSetup(ignDuration, ignoredCompanyIds, ignoredMacs)
            }

            SERVICE_ADV_V0_KEY -> {
                val raw = request.args.getOrNull(0)?.string ?: return
                val duration = request.args.getOrNull(1)?.float ?: 0f
                val perRepeatDuration = duration / REPEAT_NB
                runtime.advertiser.enqueue(raw, perRepeatDuration, REPEAT_NB)
                runtime.receiver.registerIgnoredAdvertisements(listOf(raw))
            }

            SERVICE_ADV_V1_KEY -> {
                val raw = request.args.getOrNull(0)?.string ?: return
                val duration = request.args.getOrNull(1)?.float ?: 0f
                val repeat = (request.args.getOrNull(2)?.float ?: 1f).toInt().coerceAtLeast(1)
                val ignoredAdvertisements = request.args.getOrNull(3)?.stringArray ?: emptyList()
                val ignDuration = request.args.getOrNull(4)?.float ?: 0f
                runtime.advertiser.enqueue(raw, duration, repeat)
                runtime.receiver.registerIgnoredAdvertisements(ignoredAdvertisements, ignDuration)
            }

            else -> log("Unknown ExecuteServiceRequest key=${request.key}")
        }
    }

    /** Restarts a paused scan, unless the server is closed or no client wants advertisements. */
    private fun resumeScanning(pauseToken: BluetoothScanPauseToken): Boolean = synchronized(scannerEngine) {
        val hasSubscribers = synchronized(clientsLock) { clients.any { it.subscribedAdvertisements } }
        scannerEngine.releasePause(pauseToken, !closed.get() && hasSubscribers)
    }

    /**
     * Called on the BLE scanner callback thread, which on Android is the main thread. Only cheap
     * pre-filtering happens here; dupe matching and the socket write are handed to [bleAdvEvents]
     * so we never touch the network from the main thread (NetworkOnMainThreadException).
     */
    private fun queueRawAdvertisement(advertisement: RawAdvertisement) {
        val runtime = bleAdvRuntime ?: return
        if (!runtime.receiver.setupDone) return
        val hasHomeassistantServicesSubscriber = synchronized(clientsLock) {
            clients.any { it.subscribedHomeassistantServices }
        }
        if (!hasHomeassistantServicesSubscriber) return

        bleAdvEvents.trySend(advertisement.address to advertisement.data)
    }

    private fun processRawAdvertisement(address: Long, data: ByteArray) {
        val runtime = bleAdvRuntime ?: return
        val macAddress = ProxyIdentity.longToMac(address)
        val event = runtime.receiver.onRawRecv(macAddress, data) ?: return
        broadcast(
            typeId = EspHomeMessageType.HOMEASSISTANT_SERVICE_RESPONSE,
            payload = EspHomeProtoCodec.encodeHomeassistantServiceResponse(
                service = BLE_ADV_RAW_EVENT,
                data = listOf("raw" to event.hex, "orig" to event.mac),
                isEvent = true,
            ),
        ) { it.subscribedHomeassistantServices }
    }

    private fun handleGattEvent(event: BluetoothGattProxyManager.Event) {
        when (event) {
            is BluetoothGattProxyManager.Event.DeviceLinkConnected -> {
                val macAddress = ProxyIdentity.longToMac(event.address)
                if (autoPairMacsSet.contains(macAddress)) {
                    log("Auto-pairing triggered for $macAddress upon connection")
                    scope.launch {
                        delay(50.milliseconds)
                        gattManager.createBondIfUnbonded(event.address)
                    }
                }
            }

            is BluetoothGattProxyManager.Event.DeviceConnection -> {
                if (event.linkReleased) {
                    clearAdvertisementRuntimeStateForAddress(event.address)
                }

                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_DEVICE_CONNECTION_RESPONSE,
                    payload = EspHomeProtoCodec.encodeDeviceConnectionResponse(
                        address = event.address,
                        connected = event.connected,
                        mtu = event.mtu,
                        error = event.error,
                    ),
                ) { it.gattClient in event.recipients }
            }

            is BluetoothGattProxyManager.Event.DevicePairing -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_DEVICE_PAIRING_RESPONSE,
                    payload = EspHomeProtoCodec.encodeDevicePairingResponse(
                        address = event.address,
                        paired = event.paired,
                        error = event.error,
                    ),
                ) { it.gattClient === event.client }
            }

            is BluetoothGattProxyManager.Event.DeviceUnpairing -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_DEVICE_UNPAIRING_RESPONSE,
                    payload = EspHomeProtoCodec.encodeDeviceUnpairingResponse(
                        address = event.address,
                        success = event.success,
                        error = event.error,
                    ),
                ) { it.gattClient === event.client }
            }

            is BluetoothGattProxyManager.Event.DeviceClearCache -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_DEVICE_CLEAR_CACHE_RESPONSE,
                    payload = EspHomeProtoCodec.encodeDeviceClearCacheResponse(
                        address = event.address,
                        success = event.success,
                        error = event.error,
                    ),
                ) { it.gattClient === event.client }
            }

            is BluetoothGattProxyManager.Event.ConnectionsChanged -> {
                broadcastConnectionsFree()
            }

            is BluetoothGattProxyManager.Event.GattServicesComplete -> {
                val batches = EspHomeProtoCodec.encodeGattGetServicesResponseBatches(
                    address = event.address,
                    services = event.services,
                    maxPayloadBytes = MAX_GATT_SERVICES_PAYLOAD_BYTES,
                )
                for (payload in batches) {
                    broadcast(
                        typeId = EspHomeMessageType.BLUETOOTH_GATT_GET_SERVICES_RESPONSE,
                        payload = payload,
                    ) { it.gattClient in event.recipients }
                }
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_GATT_GET_SERVICES_DONE_RESPONSE,
                    payload = EspHomeProtoCodec.encodeGattGetServicesDoneResponse(event.address),
                ) { it.gattClient in event.recipients }
            }

            is BluetoothGattProxyManager.Event.GattRead -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_GATT_READ_RESPONSE,
                    payload = EspHomeProtoCodec.encodeGattReadResponse(
                        address = event.address,
                        handle = event.handle,
                        data = event.data,
                    ),
                ) { it.gattClient === event.client }
            }

            is BluetoothGattProxyManager.Event.GattWrite -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_GATT_WRITE_RESPONSE,
                    payload = EspHomeProtoCodec.encodeGattWriteResponse(
                        address = event.address,
                        handle = event.handle,
                    ),
                ) { it.gattClient === event.client }
            }

            is BluetoothGattProxyManager.Event.GattNotify -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_GATT_NOTIFY_RESPONSE,
                    payload = EspHomeProtoCodec.encodeGattNotifyResponse(
                        address = event.address,
                        handle = event.handle,
                    ),
                ) { it.gattClient === event.client }
            }

            is BluetoothGattProxyManager.Event.GattNotifyData -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_GATT_NOTIFY_DATA_RESPONSE,
                    payload = EspHomeProtoCodec.encodeGattNotifyDataResponse(
                        address = event.address,
                        handle = event.handle,
                        data = event.data,
                    ),
                ) { it.gattClient in event.recipients }
            }

            is BluetoothGattProxyManager.Event.GattError -> {
                broadcast(
                    typeId = EspHomeMessageType.BLUETOOTH_GATT_ERROR_RESPONSE,
                    payload = EspHomeProtoCodec.encodeGattErrorResponse(
                        address = event.address,
                        handle = event.handle,
                        error = event.error,
                    ),
                ) { it.gattClient === event.client }
            }
        }
    }

    // Recount under the same lock as start/stop. A new subscription may have arrived
    // over Wi-Fi while the previous VPN connection was being torn down.
    private fun updateScannerSubscriptionState(): Unit = synchronized(scannerEngine) {
        if (closed.get()) return
        val subscriberCount = synchronized(clientsLock) { clients.count { it.subscribedAdvertisements } }

        if (subscriberCount > 0) {
            log("BLE advertisement subscribers=$subscriberCount, starting scanner (${scannerEngine.currentMode().name.lowercase()})")
            scannerEngine.start()
        } else {
            log("BLE advertisement subscribers=0, stopping scanner")
            scannerEngine.stop()
            clearAdvertisementDeliveryState("no advertisement subscribers")
        }
    }

    private fun sendConnectionsFree(session: ClientSession) {
        val allocated = gattManager.allocatedConnections()
        val limit = gattManager.connectionLimit()
        val payload = EspHomeProtoCodec.encodeConnectionsFreeResponse(
            free = (limit - allocated.size).coerceAtLeast(0),
            limit = limit,
            allocated = allocated,
        )
        session.send(EspHomeMessageType.BLUETOOTH_CONNECTIONS_FREE_RESPONSE, payload)
    }

    private fun broadcastConnectionsFree() {
        val allocated = gattManager.allocatedConnections()
        val limit = gattManager.connectionLimit()
        val payload = EspHomeProtoCodec.encodeConnectionsFreeResponse(
            free = (limit - allocated.size).coerceAtLeast(0),
            limit = limit,
            allocated = allocated,
        )
        broadcast(
            typeId = EspHomeMessageType.BLUETOOTH_CONNECTIONS_FREE_RESPONSE,
            payload = payload,
        ) { it.subscribedConnectionsFree }
    }

    private fun broadcastScannerState() {
        val subscribers = synchronized(clientsLock) { clients.filter { it.subscribedAdvertisements } }
        for (session in subscribers) {
            // Take the snapshot in send order. A blocked first client must not cause
            // an old mode to be delivered to a second client after a newer update.
            synchronized(session.writer) {
                if (session.subscribedAdvertisements) {
                    sendToSession(session, EspHomeMessageType.BLUETOOTH_SCANNER_STATE_RESPONSE, buildScannerStateResponse())
                }
            }
        }
    }

    private fun sendScannerState(session: ClientSession) = synchronized(session.writer) {
        session.send(EspHomeMessageType.BLUETOOTH_SCANNER_STATE_RESPONSE, buildScannerStateResponse())
    }

    private fun buildScannerStateResponse(): ByteArray = synchronized(scannerModes) {
        EspHomeProtoCodec.encodeScannerStateResponse(
            scannerState = scannerState,
            mode = scannerEngine.currentMode(),
            configuredMode = scannerModes.defaultMode,
        )
    }

    // API 1.15+ reads DeviceCapabilities. Older clients read the same values from DeviceInfo.
    private val bluetoothFeatureFlags = BluetoothProxyFeatureFlags.activeFeatureFlags(
        connectionParamsSupported = gattManager.supportsExactConnectionParameters(),
    )

    private fun buildDeviceInfoResponse(): ByteArray {
        val buildManufacturer = Build.MANUFACTURER.orEmpty().ifBlank { "Android" }
        return EspHomeProtoCodec.encodeDeviceInfoResponse(
            nodeName = settings.nodeName,
            macAddress = macAddress,
            esphomeVersion = EspHomeCompatibility.VERSION,
            compilationTime = "android-runtime",
            model = "Android",
            legacyBluetoothProxyVersion = 5,
            manufacturer = buildManufacturer,
            friendlyName = settings.friendlyName,
            bluetoothProxyFeatureFlags = bluetoothFeatureFlags,
            bluetoothMacAddress = macAddress,
            // On a plaintext link this flag prompts Home Assistant to install a key.
            // Only the phone can configure one. A running Noise listener uses a fixed key.
            apiEncryptionSupported = noisePsk != null,
        )
    }

    // The timer and an immediate discovery can fire together. Drain and write in
    // the same order without holding the BLE callback's queue lock during I/O.
    private fun flushPendingAdvertisements(): Unit = synchronized(flushLock) {
        if (closed.get()) return
        val hasSubscribers = synchronized(clientsLock) { clients.any { it.subscribedAdvertisements } }
        if (!hasSubscribers) {
            clearAdvertisementDeliveryState("flush with no subscribers")
            return
        }
        val batch = synchronized(pendingAdvertisementsLock) {
            drainPendingAdvertisementsLocked()
        }
        sendAdvertisementBatch(batch)
    }

    private fun sendAdvertisementBatch(batch: List<RawAdvertisement>) {
        val dedupFiltered = applyAdvertisementDedup(batch)
        val filtered = applyDiscoveryThrottle(dedupFiltered)
        if (filtered.isEmpty()) {
            return
        }

        val sent = sendAdvertisementFrames(filtered) { payload ->
            broadcast(
                typeId = EspHomeMessageType.BLUETOOTH_LE_RAW_ADVERTISEMENTS_RESPONSE,
                payload = payload,
            ) { it.subscribedAdvertisements }
        }
        if (sent == 0) return

        ProxyRuntimeState.incrementAdvertisementsForwarded(sent)
        forwardedAdvertisements += sent.toLong()
        if (forwardedAdvertisements == 1L || forwardedAdvertisements % 500L == 0L) {
            log("Forwarded BLE advertisements: $forwardedAdvertisements")
        }
    }

    private fun applyDiscoveryThrottle(batch: List<RawAdvertisement>): List<RawAdvertisement> {
        val throttleIntervalMs = settings.advertisementDiscoveryThrottleIntervalMs.toLong()
        if (throttleIntervalMs <= 0L) {
            return batch
        }

        val now = SystemClock.elapsedRealtime()
        val activeInteractionAddresses = gattManager.allocatedConnections().toHashSet()
        var shouldLogThrottleCount = false
        val forwarded = ArrayList<RawAdvertisement>(batch.size)

        synchronized(discoveryThrottleLock) {
            for (advertisement in batch) {
                if (advertisement.address in activeInteractionAddresses) {
                    continue
                }

                val state = discoveryThrottleStateByAddress[advertisement.address]
                if (state == null) {
                    discoveryThrottleStateByAddress[advertisement.address] = DiscoveryThrottleState(
                        lastSeenAtMs = now,
                        lastForwardedAtMs = now,
                        pendingAdvertisement = null,
                    )
                    forwarded += advertisement
                    continue
                }

                val rediscovered = now - state.lastSeenAtMs >= DISCOVERY_REDISCOVERY_WINDOW_MS
                state.lastSeenAtMs = now
                if (rediscovered || now - state.lastForwardedAtMs >= throttleIntervalMs) {
                    state.lastForwardedAtMs = now
                    state.pendingAdvertisement = null
                    forwarded += advertisement
                } else {
                    state.pendingAdvertisement = advertisement
                    discoveryThrottledAdvertisements += 1
                    shouldLogThrottleCount = discoveryThrottledAdvertisements == 1L ||
                        discoveryThrottledAdvertisements % 500L == 0L
                }
            }

            // Flush latest pending per address whenever the interval elapses,
            // even if no new packet for that address arrives in this cycle.
            val iterator = discoveryThrottleStateByAddress.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val state = entry.value
                if (entry.key in activeInteractionAddresses) {
                    continue
                }
                val pending = state.pendingAdvertisement
                if (pending != null && now - state.lastForwardedAtMs >= throttleIntervalMs) {
                    state.pendingAdvertisement = null
                    state.lastForwardedAtMs = now
                    forwarded += pending
                }
            }

            pruneDiscoveryThrottleStateLocked(now, throttleIntervalMs)
        }

        if (shouldLogThrottleCount) {
            log("Discovery-throttled BLE advertisements: $discoveryThrottledAdvertisements")
        }

        return forwarded
    }

    private fun applyAdvertisementDedup(batch: List<RawAdvertisement>): List<RawAdvertisement> {
        val dedupWindowMs = settings.advertisementDedupWindowMs.toLong()
        val activeInteractionAddresses = gattManager.allocatedConnections().toHashSet()
        if (dedupWindowMs <= 0L) {
            return batch
        }

        val now = SystemClock.elapsedRealtime()
        var shouldLogDedupCount = false
        val filtered = ArrayList<RawAdvertisement>(batch.size)

        synchronized(dedupLock) {
            for (advertisement in batch) {
                // Suppress advertisements for addresses with an active GATT session.
                // Those advertisements are not useful while connected and can starve
                // the same ESPHome API channel that carries GATT responses.
                if (advertisement.address in activeInteractionAddresses) {
                    continue
                }

                val fingerprint = advertisement.fingerprint()
                val last = lastForwardedAdvertisementStateByAddress[advertisement.address]
                if (last != null && now - last.forwardedAtMs < dedupWindowMs && last.fingerprint == fingerprint) {
                    deduplicatedAdvertisements += 1
                    shouldLogDedupCount = deduplicatedAdvertisements == 1L || deduplicatedAdvertisements % 500L == 0L
                    continue
                }

                lastForwardedAdvertisementStateByAddress[advertisement.address] = DedupState(
                    forwardedAtMs = now,
                    fingerprint = fingerprint,
                )
                filtered += advertisement
            }

            pruneDedupMapLocked(now, dedupWindowMs)
        }

        if (shouldLogDedupCount) {
            log("Deduplicated BLE advertisements: $deduplicatedAdvertisements")
        }

        return filtered
    }

    private fun pruneDiscoveryThrottleStateLocked(now: Long, throttleIntervalMs: Long) {
        val expirationAgeMs = maxOf(
            DISCOVERY_REDISCOVERY_WINDOW_MS * 2L,
            throttleIntervalMs * 3L,
        )
        val iterator = discoveryThrottleStateByAddress.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val state = entry.value
            if (state.pendingAdvertisement == null && now - state.lastSeenAtMs > expirationAgeMs) {
                iterator.remove()
            }
        }

        if (discoveryThrottleStateByAddress.size <= MAX_DISCOVERY_THROTTLE_ENTRIES) {
            return
        }

        val overflow = discoveryThrottleStateByAddress.size - MAX_DISCOVERY_THROTTLE_ENTRIES
        val trimIterator = discoveryThrottleStateByAddress.entries.iterator()
        repeat(overflow) {
            if (trimIterator.hasNext()) {
                trimIterator.next()
                trimIterator.remove()
            }
        }
    }

    private fun pruneDedupMapLocked(now: Long, dedupWindowMs: Long) {
        val expirationAgeMs = dedupWindowMs * 3L
        val iterator = lastForwardedAdvertisementStateByAddress.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.forwardedAtMs > expirationAgeMs) {
                iterator.remove()
            }
        }

        if (lastForwardedAdvertisementStateByAddress.size <= MAX_DEDUP_ENTRIES) {
            return
        }

        val overflow = lastForwardedAdvertisementStateByAddress.size - MAX_DEDUP_ENTRIES
        val trimIterator = lastForwardedAdvertisementStateByAddress.entries.iterator()
        repeat(overflow) {
            if (trimIterator.hasNext()) {
                trimIterator.next()
                trimIterator.remove()
            }
        }
    }

    private fun enqueuePendingAdvertisementLocked(advertisement: RawAdvertisement): Boolean {
        // Replacing a reading must keep its place in the queue. Moving an active
        // sensor to the back on every packet can starve it under sustained load.
        val dropped = pendingAdvertisements.size >= MAX_PENDING_ADVERTISEMENTS &&
            !pendingAdvertisements.containsKey(advertisement.address)
        if (dropped) pendingAdvertisements.remove(pendingAdvertisements.keys.first())
        pendingAdvertisements[advertisement.address] = advertisement
        return dropped
    }

    private fun drainPendingAdvertisementsLocked(): List<RawAdvertisement> {
        if (pendingAdvertisements.isEmpty()) {
            return emptyList()
        }
        val addressesToDrain = pendingAdvertisements.keys.take(ADVERTISEMENT_BATCH_SIZE)
        val drained = ArrayList<RawAdvertisement>(addressesToDrain.size)
        for (address in addressesToDrain) {
            pendingAdvertisements.remove(address)?.let { drained += it }
        }
        return drained
    }

    private fun broadcast(typeId: Int, payload: ByteArray, filter: (ClientSession) -> Boolean): Boolean {
        val sessions = synchronized(clientsLock) { clients.filter(filter) }
        var sent = false
        for (session in sessions) {
            if (sendToSession(session, typeId, payload)) sent = true
        }
        return sent
    }

    private fun sendToSession(session: ClientSession, typeId: Int, payload: ByteArray): Boolean {
        return runCatching {
            session.send(typeId, payload)
        }.onFailure {
            log(
                "Send failed (${messageTypeName(typeId)}) to ${session.remoteAddress}: " +
                    "${it.javaClass.simpleName}: ${it.message}",
            )
            session.closeQuietly()
            unregisterClient(session)
        }.isSuccess
    }

    private class ClientSession(
        val socket: Socket,
        val transport: EspHomeTransport,
        val remoteAddress: String,
        @Volatile var subscribedAdvertisements: Boolean = false,
        @Volatile var subscribedConnectionsFree: Boolean = false,
        @Volatile var subscribedHomeassistantServices: Boolean = false,
    ) : Closeable {
        val writer = EspHomeFrameWriter(transport, SystemClock::elapsedRealtime)
        val keepalive = EspHomeKeepalive(SystemClock::elapsedRealtime)
        val gattClient = GattClient()

        fun send(typeId: Int, payload: ByteArray) {
            writer.send(typeId, payload)
        }

        override fun close() {
            closeQuietly()
        }

        fun closeQuietly() {
            runCatching { socket.close() }
        }
    }

    private fun log(message: String) {
        onLog(message)
    }

    private fun pendingQueueStats(): PendingQueueStats {
        return synchronized(pendingAdvertisementsLock) {
            val pendingSize = pendingAdvertisements.size
            PendingQueueStats(
                pendingSize = pendingSize,
                pendingCapacity = MAX_PENDING_ADVERTISEMENTS,
                pendingUtilizationPercent = (pendingSize * 100) / MAX_PENDING_ADVERTISEMENTS,
                observedFingerprintCount = lastObservedAtByFingerprint.size,
            )
        }
    }

    private fun resetAdvertisementRuntimeState() {
        synchronized(pendingAdvertisementsLock) {
            pendingAdvertisements.clear()
            lastObservedAtByFingerprint.clear()
        }
        synchronized(dedupLock) {
            lastForwardedAdvertisementStateByAddress.clear()
        }
        synchronized(discoveryThrottleLock) {
            discoveryThrottleStateByAddress.clear()
        }
        deduplicatedAdvertisements = 0
        filteredAdvertisements = 0
        discoveryThrottledAdvertisements = 0
        immediateFlushTriggers = 0
        lastAdvertisementReceivedAtMs = 0
        lastScannerRunningAtMs = 0
        lastScannerRecoveryAtMs = 0
        lastReceiveRateSampleAtMs = 0
        lastReceiveRateSampleCount = 0
        peakReceiveRatePerSecond = 0.0
        lowRateConsecutiveChecks = 0
        forwardedAdvertisements = 0
        receivedAdvertisements = 0
        droppedAdvertisements = 0
        immediateFlushScheduled.set(false)
    }

    private fun clearAdvertisementDeliveryState(reason: String) {
        val pendingCount = synchronized(pendingAdvertisementsLock) {
            val count = pendingAdvertisements.size
            pendingAdvertisements.clear()
            lastObservedAtByFingerprint.clear()
            count
        }
        synchronized(dedupLock) {
            lastForwardedAdvertisementStateByAddress.clear()
        }
        synchronized(discoveryThrottleLock) {
            discoveryThrottleStateByAddress.clear()
        }
        if (pendingCount > 0) {
            log("Cleared $pendingCount pending BLE advertisement(s): $reason")
        }
    }

    private fun clearAdvertisementRuntimeStateForAddress(address: Long) {
        var removedObservedFingerprints = 0
        val removedPending = synchronized(pendingAdvertisementsLock) {
            val hadPending = pendingAdvertisements.remove(address) != null

            val iterator = lastObservedAtByFingerprint.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.address == address) {
                    iterator.remove()
                    removedObservedFingerprints += 1
                }
            }
            hadPending
        }

        val removedDedup = synchronized(dedupLock) {
            lastForwardedAdvertisementStateByAddress.remove(address) != null
        }
        val removedThrottle = synchronized(discoveryThrottleLock) {
            discoveryThrottleStateByAddress.remove(address) != null
        }

        if (removedPending || removedObservedFingerprints > 0 || removedDedup || removedThrottle) {
            log(
                "Cleared advertisement runtime state for ${ProxyIdentity.longToMac(address)} " +
                    "after GATT disconnect: pending=$removedPending, observed=$removedObservedFingerprints, " +
                    "dedup=$removedDedup, throttle=$removedThrottle",
            )
        }
    }

    private fun restartScannerForRecovery(reason: String, nowMs: Long): Boolean {
        if (closed.get() || !scannerEngine.isRunning()) return false
        if (synchronized(clientsLock) { clients.none { it.subscribedAdvertisements } }) return false
        if (nowMs - lastScannerRecoveryAtMs < MIN_SCANNER_RECOVERY_INTERVAL_MS) {
            return false
        }
        lastScannerRecoveryAtMs = nowMs

        log("$reason; restarting scanner")
        scannerEngine.stop()
        val started = scannerEngine.start()
        if (!started) {
            log("Scanner recovery restart failed")
            return false
        }

        resetReceiveRateTracking(nowMs)
        return true
    }

    private fun evaluateLowRateScannerHealth(nowMs: Long): String? {
        val previousSampleAtMs = lastReceiveRateSampleAtMs
        if (previousSampleAtMs <= 0L) {
            resetReceiveRateTracking(nowMs)
            return null
        }

        val sampleDurationMs = nowMs - previousSampleAtMs
        val sampleWindowMs = settings.scannerHealthCheckIntervalMs.toLong().coerceAtLeast(MIN_RATE_SAMPLE_WINDOW_MS_MIN)
        if (sampleDurationMs < sampleWindowMs) {
            return null
        }

        val totalReceived = receivedAdvertisements
        val deltaReceived = (totalReceived - lastReceiveRateSampleCount).coerceAtLeast(0L)
        val sampleRatePerSecond = (deltaReceived.toDouble() * 1000.0) / sampleDurationMs.toDouble()

        lastReceiveRateSampleAtMs = nowMs
        lastReceiveRateSampleCount = totalReceived

        val decayedPeak = peakReceiveRatePerSecond * LOW_RATE_PEAK_DECAY_FACTOR
        peakReceiveRatePerSecond = maxOf(decayedPeak, sampleRatePerSecond)

        val baselineRate = peakReceiveRatePerSecond
        if (baselineRate < LOW_RATE_BASELINE_MIN_ADS_PER_SECOND) {
            lowRateConsecutiveChecks = 0
            return null
        }

        val lowRateThreshold = baselineRate * LOW_RATE_RELATIVE_THRESHOLD
        if (sampleRatePerSecond > lowRateThreshold) {
            if (lowRateConsecutiveChecks > 0) {
                log(
                    "Scanner throughput recovered: " +
                        "${formatRate(sampleRatePerSecond)} ads/s " +
                        "(baseline=${formatRate(baselineRate)} ads/s)",
                )
            }
            lowRateConsecutiveChecks = 0
            return null
        }

        lowRateConsecutiveChecks += 1
        val requiredChecks = settings.scannerLowRateConsecutiveChecks.coerceAtLeast(1)
        val lowRateDetails = "Scanner throughput low: " +
            "${formatRate(sampleRatePerSecond)} ads/s " +
            "(baseline=${formatRate(baselineRate)} ads/s, " +
            "threshold=${formatRate(lowRateThreshold)} ads/s)"
        if (lowRateConsecutiveChecks < requiredChecks) {
            if (lowRateConsecutiveChecks == 1) {
                log("$lowRateDetails; waiting before recovery")
            }
            return null
        }

        lowRateConsecutiveChecks = 0
        return "$lowRateDetails sustained for $requiredChecks checks"
    }

    private fun resetReceiveRateTracking(nowMs: Long = SystemClock.elapsedRealtime()) {
        lastReceiveRateSampleAtMs = nowMs
        lastReceiveRateSampleCount = receivedAdvertisements
        peakReceiveRatePerSecond = 0.0
        lowRateConsecutiveChecks = 0
    }

    private fun formatRate(rate: Double): String = String.format(Locale.US, "%.2f", rate)

    private fun compileAdvertisementFilters(
        rules: List<AdvertisementFilterRule>,
    ): List<CompiledAdvertisementFilterRule> {
        if (rules.isEmpty()) {
            return emptyList()
        }

        val compiled = mutableListOf<CompiledAdvertisementFilterRule>()
        for ((id, enabled, macPattern, namePattern, minRssi) in rules) {
            if (!enabled) {
                continue
            }

            val macRegexString = macPattern.trim()
            val nameRegexString = namePattern.trim()
            val hasRssiConstraint = minRssi > NO_RSSI_FILTER_CONSTRAINT
            if (macRegexString.isEmpty() && nameRegexString.isEmpty() && !hasRssiConstraint) {
                log("Ignoring advertisement filter $id: no MAC/name regex or RSSI threshold")
                continue
            }

            val macRegex = if (macRegexString.isNotEmpty()) {
                runCatching { Regex(macRegexString, RegexOption.IGNORE_CASE) }.getOrNull()
            } else {
                null
            }
            if (macRegexString.isNotEmpty() && macRegex == null) {
                log("Ignoring advertisement filter $id: invalid MAC regex ($macRegexString)")
                continue
            }

            val nameRegex = if (nameRegexString.isNotEmpty()) {
                runCatching { Regex(nameRegexString, RegexOption.IGNORE_CASE) }.getOrNull()
            } else {
                null
            }
            if (nameRegexString.isNotEmpty() && nameRegex == null) {
                log("Ignoring advertisement filter $id: invalid name regex ($nameRegexString)")
                continue
            }

            compiled += CompiledAdvertisementFilterRule(
                macRegex = macRegex,
                nameRegex = nameRegex,
                minRssi = minRssi.coerceIn(-127, 0),
                hasRssiConstraint = hasRssiConstraint,
            )
        }

        if (compiled.isEmpty() && rules.any { it.enabled }) {
            log("No valid enabled advertisement filters; forwarding all BLE advertisements")
        }

        return compiled
    }

    private fun matchesConfiguredAdvertisementFilters(advertisement: RawAdvertisement): Boolean {
        return compiledAdvertisementFilters.isEmpty() ||
            compiledAdvertisementFilters.any { it.matches(advertisement) }
    }

    private data class ServiceDef(
        val name: String,
        val key: Int,
        val args: List<Pair<String, EspHomeProtoCodec.ServiceArgType>>,
    )

    private data class BleAdvRuntime(
        val advertiser: BleAdvertiseManager,
        val receiver: BleAdvProxyManager,
    )

    companion object {
        private const val ADAPTER_NAME_OBJECT_ID = "ble_adv_proxy_name"
        private const val ADAPTER_NAME_KEY = 1001
        private const val SERVICE_SETUP_KEY = 1002
        private const val SERVICE_ADV_V0_KEY = 1003
        private const val SERVICE_ADV_V1_KEY = 1004
        private const val REPEAT_NB = 3
        private const val BLE_ADV_RAW_EVENT = "esphome.ble_adv.raw_adv"

        private val BLE_ADV_SERVICES = listOf(
            ServiceDef(
                name = "setup_svc_v0",
                key = SERVICE_SETUP_KEY,
                args = listOf(
                    "ignored_duration" to EspHomeProtoCodec.ServiceArgType.FLOAT,
                    "ignored_cids" to EspHomeProtoCodec.ServiceArgType.FLOAT_ARRAY,
                    "ignored_macs" to EspHomeProtoCodec.ServiceArgType.STRING_ARRAY,
                ),
            ),
            ServiceDef(
                name = "adv_svc",
                key = SERVICE_ADV_V0_KEY,
                args = listOf(
                    "raw" to EspHomeProtoCodec.ServiceArgType.STRING,
                    "duration" to EspHomeProtoCodec.ServiceArgType.FLOAT,
                ),
            ),
            ServiceDef(
                name = "adv_svc_v1",
                key = SERVICE_ADV_V1_KEY,
                args = listOf(
                    "raw" to EspHomeProtoCodec.ServiceArgType.STRING,
                    "duration" to EspHomeProtoCodec.ServiceArgType.FLOAT,
                    "repeat" to EspHomeProtoCodec.ServiceArgType.FLOAT,
                    "ignored_advs" to EspHomeProtoCodec.ServiceArgType.STRING_ARRAY,
                    "ignored_duration" to EspHomeProtoCodec.ServiceArgType.FLOAT,
                ),
            ),
        )

        private const val BLE_ADV_EVENT_QUEUE_CAPACITY = 512
        private const val MAX_CONNECTION_SLOTS = 5
        private const val ADVERTISEMENT_BATCH_SIZE = 16
        private const val MAX_GATT_SERVICES_PAYLOAD_BYTES = 1_360
        private const val MAX_PENDING_ADVERTISEMENTS = 2_048
        private const val MAX_DISCOVERY_OBSERVATION_ENTRIES = 20_000
        private const val MAX_DEDUP_ENTRIES = 10_000
        private const val MAX_DISCOVERY_THROTTLE_ENTRIES = 10_000
        private const val DISCOVERY_REDISCOVERY_WINDOW_MS = 30L * 60L * 1000L
        private const val DEFAULT_SCANNER_STALL_TIMEOUT_MS = 45_000L
        private const val MIN_SCANNER_RECOVERY_INTERVAL_MS = 30_000L
        private const val MIN_RATE_SAMPLE_WINDOW_MS_MIN = 1_000L
        private const val LOW_RATE_BASELINE_MIN_ADS_PER_SECOND = 5.0
        private const val LOW_RATE_RELATIVE_THRESHOLD = 0.12
        private const val LOW_RATE_PEAK_DECAY_FACTOR = 0.96
        private const val NO_RSSI_FILTER_CONSTRAINT = -127
        private val EMPTY_PAYLOAD = ByteArray(0)
        private val REQUIRES_ENCRYPTION_HINT_FRAME = byteArrayOf(0x01, 0x00, 0x00)

        // The throttle can release many addresses at once, even on an empty input batch.
        internal fun sendAdvertisementFrames(
            readings: List<RawAdvertisement>,
            send: (ByteArray) -> Boolean,
        ): Int {
            var sent = 0
            while (sent < readings.size) {
                val end = minOf(sent + ADVERTISEMENT_BATCH_SIZE, readings.size)
                val payload = EspHomeProtoCodec.encodeRawAdvertisementsResponse(readings.subList(sent, end))
                if (!send(payload)) break
                sent = end
            }
            return sent
        }

        private fun decodeNoisePsk(encodedPsk: String): ByteArray? {
            if (encodedPsk.isBlank()) {
                return null
            }

            val normalized = encodedPsk.filterNot(Char::isWhitespace)
            val decoded = try {
                Base64.decode(normalized, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException(
                    "ESPHome API encryption key must be a valid base64 value",
                    e,
                )
            }

            if (decoded.size != 32) {
                throw IllegalArgumentException(
                    "ESPHome API encryption key must decode to 32 bytes (got ${decoded.size})",
                )
            }

            return decoded
        }

        private fun messageTypeName(typeId: Int?): String {
            if (typeId == null) {
                return "none"
            }
            return when (typeId) {
                EspHomeMessageType.HELLO_REQUEST -> "HELLO_REQUEST(1)"
                EspHomeMessageType.HELLO_RESPONSE -> "HELLO_RESPONSE(2)"
                EspHomeMessageType.DISCONNECT_REQUEST -> "DISCONNECT_REQUEST(5)"
                EspHomeMessageType.DISCONNECT_RESPONSE -> "DISCONNECT_RESPONSE(6)"
                EspHomeMessageType.PING_REQUEST -> "PING_REQUEST(7)"
                EspHomeMessageType.PING_RESPONSE -> "PING_RESPONSE(8)"
                EspHomeMessageType.DEVICE_INFO_REQUEST -> "DEVICE_INFO_REQUEST(9)"
                EspHomeMessageType.DEVICE_INFO_RESPONSE -> "DEVICE_INFO_RESPONSE(10)"
                EspHomeMessageType.DEVICE_CAPABILITIES_REQUEST -> "DEVICE_CAPABILITIES_REQUEST(149)"
                EspHomeMessageType.DEVICE_CAPABILITIES_RESPONSE -> "DEVICE_CAPABILITIES_RESPONSE(150)"
                EspHomeMessageType.NOISE_ENCRYPTION_SET_KEY_REQUEST -> "NOISE_ENCRYPTION_SET_KEY_REQUEST(124)"
                EspHomeMessageType.NOISE_ENCRYPTION_SET_KEY_RESPONSE -> "NOISE_ENCRYPTION_SET_KEY_RESPONSE(125)"
                EspHomeMessageType.LIST_ENTITIES_REQUEST -> "LIST_ENTITIES_REQUEST(11)"
                EspHomeMessageType.LIST_ENTITIES_TEXT_SENSOR_RESPONSE -> "LIST_ENTITIES_TEXT_SENSOR_RESPONSE(18)"
                EspHomeMessageType.LIST_ENTITIES_DONE_RESPONSE -> "LIST_ENTITIES_DONE_RESPONSE(19)"
                EspHomeMessageType.SUBSCRIBE_STATES_REQUEST -> "SUBSCRIBE_STATES_REQUEST(20)"
                EspHomeMessageType.TEXT_SENSOR_STATE_RESPONSE -> "TEXT_SENSOR_STATE_RESPONSE(27)"
                EspHomeMessageType.SUBSCRIBE_HOMEASSISTANT_SERVICES_REQUEST -> "SUBSCRIBE_HOMEASSISTANT_SERVICES_REQUEST(34)"
                EspHomeMessageType.HOMEASSISTANT_SERVICE_RESPONSE -> "HOMEASSISTANT_SERVICE_RESPONSE(35)"
                38 -> "SUBSCRIBE_HOMEASSISTANT_STATES_REQUEST(38)"
                EspHomeMessageType.LIST_ENTITIES_SERVICES_RESPONSE -> "LIST_ENTITIES_SERVICES_RESPONSE(41)"
                EspHomeMessageType.EXECUTE_SERVICE_REQUEST -> "EXECUTE_SERVICE_REQUEST(42)"
                EspHomeMessageType.SUBSCRIBE_BLUETOOTH_LE_ADVERTISEMENTS_REQUEST -> "SUBSCRIBE_BLE_ADVERTISEMENTS_REQUEST(66)"
                EspHomeMessageType.BLUETOOTH_DEVICE_REQUEST -> "BLUETOOTH_DEVICE_REQUEST(68)"
                EspHomeMessageType.BLUETOOTH_DEVICE_CONNECTION_RESPONSE -> "BLUETOOTH_DEVICE_CONNECTION_RESPONSE(69)"
                EspHomeMessageType.BLUETOOTH_GATT_GET_SERVICES_REQUEST -> "BLUETOOTH_GATT_GET_SERVICES_REQUEST(70)"
                EspHomeMessageType.BLUETOOTH_GATT_GET_SERVICES_RESPONSE -> "BLUETOOTH_GATT_GET_SERVICES_RESPONSE(71)"
                EspHomeMessageType.BLUETOOTH_GATT_GET_SERVICES_DONE_RESPONSE -> "BLUETOOTH_GATT_GET_SERVICES_DONE_RESPONSE(72)"
                EspHomeMessageType.BLUETOOTH_GATT_READ_REQUEST -> "BLUETOOTH_GATT_READ_REQUEST(73)"
                EspHomeMessageType.BLUETOOTH_GATT_READ_RESPONSE -> "BLUETOOTH_GATT_READ_RESPONSE(74)"
                EspHomeMessageType.BLUETOOTH_GATT_WRITE_REQUEST -> "BLUETOOTH_GATT_WRITE_REQUEST(75)"
                EspHomeMessageType.BLUETOOTH_GATT_READ_DESCRIPTOR_REQUEST -> "BLUETOOTH_GATT_READ_DESCRIPTOR_REQUEST(76)"
                EspHomeMessageType.BLUETOOTH_GATT_WRITE_DESCRIPTOR_REQUEST -> "BLUETOOTH_GATT_WRITE_DESCRIPTOR_REQUEST(77)"
                EspHomeMessageType.BLUETOOTH_GATT_NOTIFY_REQUEST -> "BLUETOOTH_GATT_NOTIFY_REQUEST(78)"
                EspHomeMessageType.BLUETOOTH_GATT_NOTIFY_DATA_RESPONSE -> "BLUETOOTH_GATT_NOTIFY_DATA_RESPONSE(79)"
                EspHomeMessageType.SUBSCRIBE_BLUETOOTH_CONNECTIONS_FREE_REQUEST -> "SUBSCRIBE_BLUETOOTH_CONNECTIONS_FREE_REQUEST(80)"
                EspHomeMessageType.BLUETOOTH_CONNECTIONS_FREE_RESPONSE -> "BLUETOOTH_CONNECTIONS_FREE_RESPONSE(81)"
                EspHomeMessageType.BLUETOOTH_GATT_ERROR_RESPONSE -> "BLUETOOTH_GATT_ERROR_RESPONSE(82)"
                EspHomeMessageType.BLUETOOTH_GATT_WRITE_RESPONSE -> "BLUETOOTH_GATT_WRITE_RESPONSE(83)"
                EspHomeMessageType.BLUETOOTH_GATT_NOTIFY_RESPONSE -> "BLUETOOTH_GATT_NOTIFY_RESPONSE(84)"
                EspHomeMessageType.BLUETOOTH_DEVICE_PAIRING_RESPONSE -> "BLUETOOTH_DEVICE_PAIRING_RESPONSE(85)"
                EspHomeMessageType.BLUETOOTH_DEVICE_UNPAIRING_RESPONSE -> "BLUETOOTH_DEVICE_UNPAIRING_RESPONSE(86)"
                EspHomeMessageType.UNSUBSCRIBE_BLUETOOTH_LE_ADVERTISEMENTS_REQUEST -> "UNSUBSCRIBE_BLE_ADVERTISEMENTS_REQUEST(87)"
                EspHomeMessageType.BLUETOOTH_DEVICE_CLEAR_CACHE_RESPONSE -> "BLUETOOTH_DEVICE_CLEAR_CACHE_RESPONSE(88)"
                EspHomeMessageType.BLUETOOTH_LE_RAW_ADVERTISEMENTS_RESPONSE -> "BLUETOOTH_LE_RAW_ADVERTISEMENTS_RESPONSE(93)"
                EspHomeMessageType.BLUETOOTH_SCANNER_STATE_RESPONSE -> "BLUETOOTH_SCANNER_STATE_RESPONSE(126)"
                EspHomeMessageType.BLUETOOTH_SCANNER_SET_MODE_REQUEST -> "BLUETOOTH_SCANNER_SET_MODE_REQUEST(127)"
                EspHomeMessageType.BLUETOOTH_SET_CONNECTION_PARAMS_REQUEST -> "BLUETOOTH_SET_CONNECTION_PARAMS_REQUEST(145)"
                EspHomeMessageType.BLUETOOTH_SET_CONNECTION_PARAMS_RESPONSE -> "BLUETOOTH_SET_CONNECTION_PARAMS_RESPONSE(146)"
                else -> "type=$typeId"
            }
        }
    }

    private data class CompiledAdvertisementFilterRule(
        val macRegex: Regex?,
        val nameRegex: Regex?,
        val minRssi: Int,
        val hasRssiConstraint: Boolean,
    ) {
        fun matches(advertisement: RawAdvertisement): Boolean {
            if (hasRssiConstraint && advertisement.rssi < minRssi) {
                return false
            }

            if (macRegex != null) {
                val macAddress = ProxyIdentity.longToMac(advertisement.address)
                if (!macRegex.containsMatchIn(macAddress)) {
                    return false
                }
            }

            if (nameRegex != null) {
                val name = advertisement.name.orEmpty()
                if (!nameRegex.containsMatchIn(name)) {
                    return false
                }
            }

            return true
        }
    }

    private data class DedupState(
        val forwardedAtMs: Long,
        val fingerprint: RawAdvertisement,
    )

    private data class DiscoveryThrottleState(
        var lastSeenAtMs: Long,
        var lastForwardedAtMs: Long,
        var pendingAdvertisement: RawAdvertisement?,
    )

    private data class PendingQueueStats(
        val pendingSize: Int,
        val pendingCapacity: Int,
        val pendingUtilizationPercent: Int,
        val observedFingerprintCount: Int,
    )
}
