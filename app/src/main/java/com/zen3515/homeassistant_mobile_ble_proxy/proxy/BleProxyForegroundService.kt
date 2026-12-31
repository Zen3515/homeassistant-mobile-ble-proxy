package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.ResultReceiver
import androidx.core.content.getSystemService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.zen3515.homeassistant_mobile_ble_proxy.MainActivity
import com.zen3515.homeassistant_mobile_ble_proxy.R
import kotlinx.coroutines.currentCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID

class BleProxyForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val settingsRepository by lazy { SettingsRepository(applicationContext) }
    private val settingsMutationLock = Any()
    private val pendingTargetAddresses = mutableSetOf<String>()
    private val lifecycleCoordinator = ServiceLifecycleCoordinator()

    @Volatile
    private var started = false

    private var currentSettings = ProxySettings()
    private var macAddress: String = "00:00:00:00:00:00"
    private var listeningPort: Int = 0

    private var scannerEngine: BluetoothScanEngine? = null
    private var apiServer: EspHomeApiServer? = null
    private var nsdAdvertiser: EspHomeNsdAdvertiser? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var scannerHealthJob: Job? = null
    private var wakeLockRenewalJob: Job? = null
    private var settingsSyncJob: Job? = null
    private var startupJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var bluetoothReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CrashDiagnostics.recordLifecycle(
            "service command=${intent?.action ?: "restart"} startId=$startId",
        )
        when (intent?.action) {
            ProxyServiceController.ACTION_STOP -> {
                CrashDiagnostics.recordLifecycle("service stop-command begin startId=$startId")
                logRuntime("Stop requested")
                val stopGeneration = lifecycleCoordinator.requestStop()
                cancelStartup()
                stopProxy()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                lifecycleCoordinator.markStopped(stopGeneration)
                stopSelfResult(startId)
                CrashDiagnostics.recordLifecycle("service stop-command complete startId=$startId")
                return START_NOT_STICKY
            }

            ProxyServiceController.ACTION_START, null -> {
                val tileStartResult = intent?.let {
                    IntentCompat.getParcelableExtra(it, ProxyServiceController.EXTRA_TILE_START_RESULT, ResultReceiver::class.java)
                }
                logRuntime("Start requested")
                val token = lifecycleCoordinator.requestStart(startId)
                if (token == null) {
                    CrashDiagnostics.recordLifecycle("service startup ignored startId=$startId")
                    logRuntime("Start ignored (already starting or running)")
                    if (tileStartResult != null) {
                        // A concurrent boot start may have fallen back to connectedDevice-only.
                        val needsLocation = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            (foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) == 0
                        val ready = !needsLocation || promoteToForeground(startId, requireScanLocation = true)
                        tileStartResult.send(if (ready) Activity.RESULT_OK else Activity.RESULT_CANCELED, null)
                    }
                    return START_STICKY
                }

                if (!promoteToForeground(startId, requireScanLocation = tileStartResult != null)) {
                    lifecycleCoordinator.markStartFailed(token)
                    started = false
                    stopSelfResult(startId)
                    tileStartResult?.send(Activity.RESULT_CANCELED, null)
                    return START_NOT_STICKY
                }

                started = true
                tileStartResult?.send(Activity.RESULT_OK, null)
                startupJob = scope.launch { startProxy(token) }
                return START_STICKY
            }

            else -> return START_STICKY
        }
    }

    override fun onDestroy() {
        CrashDiagnostics.recordLifecycle("service onDestroy begin")
        val stopGeneration = lifecycleCoordinator.requestStop()
        cancelStartup()
        stopProxy()
        lifecycleCoordinator.markStopped(stopGeneration)
        scope.cancel()
        CrashDiagnostics.recordLifecycle("service onDestroy complete")
        super.onDestroy()
    }

    private fun promoteToForeground(startId: Int, requireScanLocation: Boolean): Boolean {
        return runCatching {
            ensureNotificationChannel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val connectedDeviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                val hasFineLocationPermission = ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.ACCESS_FINE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED
                check(!requireScanLocation || hasFineLocationPermission) { "Precise location is required for BLE scanning" }
                val locationType = if (hasFineLocationPermission) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    0
                }
                val preferredType = connectedDeviceType or locationType
                runCatching {
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification("Starting proxy"),
                        preferredType,
                    )
                }.getOrElse { preferredError ->
                    // A successful tile start must retain access to BLE advertisements after the UI closes.
                    if (requireScanLocation) throw preferredError
                    logRuntime(
                        "Foreground type $preferredType failed (${preferredError.message}); " +
                            "falling back to connectedDevice only",
                    )
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification("Starting proxy"),
                        connectedDeviceType,
                    )
                }
            } else {
                startForeground(NOTIFICATION_ID, buildNotification("Starting proxy"))
            }
        }.fold(
            onSuccess = {
                CrashDiagnostics.recordLifecycle("service foreground active startId=$startId")
                true
            },
            onFailure = { error ->
                val detail = error.message ?: error.javaClass.simpleName
                CrashDiagnostics.recordLifecycle(
                    "service foreground failed startId=$startId type=${error.javaClass.simpleName}",
                )
                ProxyRuntimeState.setError("Unable to start foreground proxy: $detail")
                logRuntime("Unable to start foreground proxy: $detail")
                false
            },
        )
    }

    private fun cancelStartup() {
        startupJob?.cancel()
        startupJob = null
    }

    private suspend fun startProxy(token: ServiceLifecycleCoordinator.StartToken) {
        val startId = token.startId
        CrashDiagnostics.recordLifecycle(
            "service startup begin startId=$startId generation=${token.generation}",
        )
        try {
            registerScreenReceiver()
            acquireWakeLockIfNeeded()
            startWakeLockRenewal()
            ProxyRuntimeState.resetCounters()
            currentSettings = settingsRepository.settings.first()
            ProxyRuntimeState.setLogcatMirroringEnabled(currentSettings.bleAdvProxyEnabled)
            logRuntime("Initializing proxy runtime")
            currentCoroutineContext().ensureActive()
            if (!lifecycleCoordinator.isCurrent(token)) {
                return
            }
            CrashDiagnostics.recordLifecycle("service startup settings-loaded startId=$startId")
            if (!isBatteryOptimizationIgnored()) {
                logRuntime(
                    "Battery optimization is enabled; unrestricted battery is recommended for " +
                        "lock-screen BLE scanning",
                )
            }
            macAddress = ProxyIdentity.resolveMacAddress(
                context = applicationContext,
                overrideMac = currentSettings.bluetoothMacOverride,
            )
            val enabledFilterCount = currentSettings.advertisementFilters.count { it.enabled }
            logRuntime(
                "Loaded settings: node=${currentSettings.nodeName}, port=${currentSettings.apiPort}, " +
                    "scanner=${currentSettings.scannerMode.name.lowercase()}, " +
                    "flush=${currentSettings.advertisementFlushIntervalMs}ms, " +
                    "dedup=${currentSettings.advertisementDedupWindowMs}ms, " +
                    "discovery_throttle=${currentSettings.advertisementDiscoveryThrottleIntervalMs}ms, " +
                    "watchdog_interval=${currentSettings.scannerHealthCheckIntervalMs}ms, " +
                    "low_rate_checks=${currentSettings.scannerLowRateConsecutiveChecks}, " +
                    "nsd=${currentSettings.nsdInterfaceMode.name.lowercase()}, " +
                    "nsd_order=${currentSettings.nsdTransportOrder.joinToString(">") { it.name.lowercase() }}, " +
                    "filters=${if (enabledFilterCount == 0) "allow-all" else "$enabledFilterCount"}, " +
                    "lock_targets=${currentSettings.managedTargetDevices.size}, " +
                    "auto_add=${if (currentSettings.autoAddMatchedDevicesToLockScreenTargets) "on" else "off"}, " +
                    "gatt_notify_log=${if (currentSettings.verboseGattNotifyDataLogging) "verbose" else "normal"}, " +
                    "encryption=${if (currentSettings.espHomeApiEncryptionKey.isBlank()) "off" else "on"}",
            )

            scannerEngine = BluetoothScanEngine(
                context = applicationContext,
                managedTargetDevices = currentSettings.managedTargetDevices,
                onAdvertisement = { advertisement ->
                    apiServer?.publishAdvertisement(advertisement)
                },
                onStateChanged = { state ->
                    ProxyRuntimeState.setScannerState(state, scannerEngine?.currentMode())
                    logRuntime("Scanner state: ${state.name.lowercase()}")
                    apiServer?.onScannerStateChanged(state)
                    updateNotification("Scanner: ${state.name.lowercase()}")
                },
                onProfileChanged = { profile ->
                    ProxyRuntimeState.setActiveScanProfile(profile)
                },
                onError = { message ->
                    ProxyRuntimeState.setError(message)
                    logRuntime("Scanner error: $message")
                    updateNotification(message)
                },
                onLog = { message ->
                    logRuntime("Scanner info: $message")
                },
            )
            reconcileScannerProfile(reason = "startup")
            CrashDiagnostics.recordLifecycle("service startup scanner-created startId=$startId")

            nsdAdvertiser = EspHomeNsdAdvertiser(
                context = applicationContext,
                onError = { message ->
                    ProxyRuntimeState.setError(message)
                    logRuntime("mDNS error: $message")
                    updateNotification(message)
                },
                onLog = { message ->
                    logRuntime("mDNS info: $message")
                },
            )

            val activeFilters = currentSettings.advertisementFilters
            val server = EspHomeApiServer(
                context = applicationContext,
                settings = currentSettings,
                macAddress = macAddress,
                scannerEngine = scannerEngine!!,
                isVerboseGattNotifyDataLoggingEnabled = {
                    synchronized(settingsMutationLock) {
                        currentSettings.verboseGattNotifyDataLogging
                    }
                },
                onAdvertisementMatchedFilters = { advertisement ->
                    handleMatchedAdvertisementForLockScreenTargets(advertisement, activeFilters)
                },
                onError = { message ->
                    ProxyRuntimeState.setError(message)
                    logRuntime("Server error: $message")
                    updateNotification(message)
                },
                onLog = { message ->
                    logRuntime(message)
                },
            )
            apiServer = server
            registerBluetoothReceiver()
            val port = server.start()
            CrashDiagnostics.recordLifecycle("service startup server-bound startId=$startId")
            listeningPort = port
            nsdAdvertiser?.register(currentSettings, macAddress, port)
            if (!lifecycleCoordinator.markRunning(token)) {
                stopProxy()
                return
            }
            ProxyRuntimeState.setServiceRunning(true, port)
            logRuntime("Proxy listening on 0.0.0.0:$port (mac=$macAddress)")
            startSettingsSync()
            startScannerHealthWatchdog()
            updateNotification("Listening on port $port")
            CrashDiagnostics.recordLifecycle("service startup complete startId=$startId")
        } catch (cancelled: CancellationException) {
            CrashDiagnostics.recordLifecycle(
                "service startup cancelled startId=$startId generation=${token.generation}",
            )
            throw cancelled
        } catch (error: Exception) {
            val cleanupStartId = lifecycleCoordinator.latestStartId(token)
            if (!lifecycleCoordinator.markStartFailed(token)) {
                CrashDiagnostics.recordLifecycle(
                    "service stale startup failure ignored startId=$startId generation=${token.generation}",
                )
                return
            }
            CrashDiagnostics.recordLifecycle(
                "service startup failed startId=$startId type=${error.javaClass.simpleName}",
            )
            val detail = error.message ?: error.javaClass.simpleName
            ProxyRuntimeState.setError("Failed to start proxy: $detail")
            logRuntime("Failed to start proxy: $detail")
            stopProxy()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            cleanupStartId?.let(::stopSelfResult)
        } finally {
            if (lifecycleCoordinator.isCurrent(token)) {
                startupJob = null
            }
        }
    }

    private fun stopProxy() {
        CrashDiagnostics.recordLifecycle("service teardown begin")
        logRuntime("Stopping proxy")
        scannerHealthJob?.cancel()
        scannerHealthJob = null
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = null
        settingsSyncJob?.cancel()
        settingsSyncJob = null

        val server = apiServer
        apiServer = null
        bluetoothReceiver?.let { runCatching { unregisterReceiver(it) } }
        bluetoothReceiver = null
        runCatching { server?.stop() }.onFailure { error ->
            logRuntime("API server teardown failed: ${error.message ?: error.javaClass.simpleName}")
        }

        val scanner = scannerEngine
        scannerEngine = null
        runCatching { scanner?.shutdown() }.onFailure { error ->
            logRuntime("Scanner teardown failed: ${error.message ?: error.javaClass.simpleName}")
        }
        listeningPort = 0

        val advertiser = nsdAdvertiser
        nsdAdvertiser = null
        runCatching { advertiser?.shutdown() }.onFailure { error ->
            logRuntime("mDNS teardown failed: ${error.message ?: error.javaClass.simpleName}")
        }

        started = false
        ProxyRuntimeState.setServiceRunning(false)
        ProxyRuntimeState.setScannerState(RuntimeScannerState.IDLE)
        ProxyRuntimeState.setDesiredScanProfile(null)
        ProxyRuntimeState.setActiveScanProfile(null)
        unregisterScreenReceiver()
        releaseWakeLockIfHeld()
        logRuntime("Proxy stopped")
        ProxyRuntimeState.setLogcatMirroringEnabled(false)
        CrashDiagnostics.recordLifecycle("service teardown complete")
    }

    private fun startScannerHealthWatchdog() {
        scannerHealthJob?.cancel()
        val checkIntervalMs = currentSettings.scannerHealthCheckIntervalMs.toLong()
        scannerHealthJob = scope.launch {
            while (isActive && started) {
                delay(checkIntervalMs.milliseconds)
                val restarted = runCatching {
                    apiServer?.recoverScannerIfStalled(SCANNER_STALL_TIMEOUT_MS) ?: false
                }.getOrElse { error ->
                    logRuntime("Scanner watchdog error: ${error.message}")
                    false
                }
                if (restarted) {
                    logRuntime("Scanner watchdog restarted scanner after stall")
                }
            }
        }
    }

    private fun startSettingsSync() {
        settingsSyncJob?.cancel()
        // Only the network selection changes live. The name and encryption mode
        // advertised by mDNS must still match the listener until it restarts.
        val listenerSettings = currentSettings
        settingsSyncJob = scope.launch {
            settingsRepository.settings.collectLatest { updatedSettings ->
                val previousSettings = synchronized(settingsMutationLock) {
                    val previous = currentSettings
                    currentSettings = updatedSettings
                    previous
                }

                val scanner = scannerEngine
                scanner?.updateManagedTargetDevices(updatedSettings.managedTargetDevices)
                if (previousSettings.scannerMode != updatedSettings.scannerMode) {
                    apiServer?.updateDefaultScannerMode(updatedSettings.scannerMode)
                }

                val oldTargets = previousSettings.managedTargetDevices
                val newTargets = updatedSettings.managedTargetDevices
                if (oldTargets != newTargets &&
                    LockScreenFilter.forTargets(oldTargets).toSet() != LockScreenFilter.forTargets(newTargets).toSet()
                ) {
                    reconcileScannerProfile(
                        reason = "managed_target_settings_updated",
                        forceRestartIfSameProfile = true,
                    )
                }

                val nsdSettingsChanged = previousSettings.nsdInterfaceMode != updatedSettings.nsdInterfaceMode ||
                    previousSettings.nsdTransportOrder != updatedSettings.nsdTransportOrder
                val port = listeningPort
                if (nsdSettingsChanged && port > 0) {
                    logRuntime(
                        "mDNS settings updated; re-registering " +
                            "(mode=${updatedSettings.nsdInterfaceMode.name.lowercase()}, " +
                            "order=${updatedSettings.nsdTransportOrder.joinToString(">") { it.name.lowercase() }})",
                    )
                    val discoverySettings = listenerSettings.copy(
                        nsdInterfaceMode = updatedSettings.nsdInterfaceMode,
                        nsdTransportOrder = updatedSettings.nsdTransportOrder,
                    )
                    nsdAdvertiser?.register(discoverySettings, macAddress, port)
                }
            }
        }
    }

    private fun acquireWakeLockIfNeeded() {
        val manager = getSystemService<PowerManager>() ?: run {
            logRuntime("WakeLock unavailable: PowerManager is null")
            return
        }

        val lock = wakeLock ?: manager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:ble_proxy",
        ).apply {
            setReferenceCounted(false)
            wakeLock = this
        }

        if (!lock.isHeld) {
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            logRuntime("Acquired partial WakeLock (${WAKE_LOCK_TIMEOUT_MS}ms timeout)")
        }
    }

    private fun startWakeLockRenewal() {
        wakeLockRenewalJob?.cancel()
        wakeLockRenewalJob = scope.launch {
            while (isActive && started) {
                delay(WAKE_LOCK_RENEWAL_INTERVAL_MS.milliseconds)
                val lock = wakeLock ?: continue
                if (!lock.isHeld) {
                    acquireWakeLockIfNeeded()
                    logRuntime("Renewed partial WakeLock")
                }
            }
        }
    }

    private fun registerBluetoothReceiver() {
        if (bluetoothReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                if (bluetoothReceiver !== this || intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val enabled = when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> true
                    BluetoothAdapter.STATE_OFF -> false
                    else -> return
                }
                logRuntime("Bluetooth adapter ${if (enabled) "enabled" else "disabled"}")
                apiServer?.onBluetoothStateChanged(enabled)
            }
        }
        // Bluetooth runs under a separate UID. Only accept its protected system action.
        try {
            ContextCompat.registerReceiver(
                this, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
            bluetoothReceiver = receiver
        } catch (error: RuntimeException) {
            logRuntime("Bluetooth state listener unavailable, using scanner watchdog: ${error.message}")
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiver != null) {
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        acquireWakeLockIfNeeded()
                        logRuntime("Screen turned off; ensured partial WakeLock is held")
                        reconcileScannerProfile(reason = "screen_off")
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        logRuntime("Screen turned on")
                        reconcileScannerProfile(reason = "screen_on")
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        logRuntime("User present")
                        reconcileScannerProfile(reason = "user_present")
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        screenReceiver = receiver
    }

    private fun unregisterScreenReceiver() {
        val receiver = screenReceiver ?: return
        runCatching { unregisterReceiver(receiver) }
        screenReceiver = null
    }

    private fun isBatteryOptimizationIgnored(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val powerManager = getSystemService<PowerManager>() ?: return false
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isScreenInteractive(): Boolean {
        val powerManager = getSystemService<PowerManager>() ?: return true
        return powerManager.isInteractive
    }

    private fun isKeyguardLocked(): Boolean {
        val keyguardManager = getSystemService<KeyguardManager>() ?: return false
        return keyguardManager.isKeyguardLocked
    }

    private fun platformEligibleLockScreenTargetCount(): Int {
        return BluetoothScanEngine.platformEligibleTargetCount(currentSettings.managedTargetDevices)
    }

    private fun computeDesiredScanProfile(): ScanProfile {
        val interactive = isScreenInteractive()
        val keyguardLocked = isKeyguardLocked()
        val eligibleTargetCount = platformEligibleLockScreenTargetCount()
        return if (interactive && !keyguardLocked) {
            ScanProfile.UNLOCKED_BROAD
        } else if (eligibleTargetCount > 0) {
            ScanProfile.LOCKED_TARGETED
        } else {
            ScanProfile.LOCKED_BROAD_FALLBACK
        }
    }

    private fun reconcileScannerProfile(
        reason: String,
        forceRestartIfSameProfile: Boolean = false,
    ) {
        val scanner = scannerEngine ?: return
        val interactive = isScreenInteractive()
        val keyguardLocked = isKeyguardLocked()
        val targetFilters = platformEligibleLockScreenTargetCount()
        val desiredProfile = computeDesiredScanProfile()
        val currentProfile = scanner.currentProfile()
        val shouldForceRestart =
            forceRestartIfSameProfile &&
                scanner.isRunning() &&
                desiredProfile == currentProfile &&
                desiredProfile == ScanProfile.LOCKED_TARGETED

        ProxyRuntimeState.setDesiredScanProfile(desiredProfile)

        logRuntime(
            "Scanner profile reconcile: reason=$reason interactive=${if (interactive) "on" else "off"} " +
                "keyguard_locked=$keyguardLocked target_filters=$targetFilters old=${currentProfile.name} " +
                "new=${desiredProfile.name} running=${scanner.isRunning()} force_restart=$shouldForceRestart",
        )

        val profileChanged = currentProfile != desiredProfile
        if (!profileChanged && !shouldForceRestart) {
            return
        }

        val restarted = scanner.restartForProfile(desiredProfile)
        if (scanner.isRunning()) {
            if (restarted) {
                logRuntime("Restarted scanner for profile ${desiredProfile.name} (reason=$reason)")
            } else {
                logRuntime("Scanner restart for profile ${desiredProfile.name} did not complete (reason=$reason)")
            }
        } else {
            logRuntime("Stored scanner profile ${desiredProfile.name} for next scanner start (reason=$reason)")
        }
    }

    private fun handleMatchedAdvertisementForLockScreenTargets(
        advertisement: RawAdvertisement,
        activeFilters: List<AdvertisementFilterRule>,
    ) {
        val mac = synchronized(settingsMutationLock) {
            if (!currentSettings.autoAddMatchedDevicesToLockScreenTargets ||
                currentSettings.advertisementFilters != activeFilters
            ) return
            val address = ProxyIdentity.longToMac(advertisement.address)
            if (currentSettings.managedTargetDevices.any { ProxyIdentity.normalizeMacAddress(it.macAddress) == address } ||
                !pendingTargetAddresses.add(address)
            ) return
            address
        }
        val target = ManagedTargetDevice(
            id = UUID.randomUUID().toString(),
            macAddress = mac,
            name = advertisement.name.orEmpty().trim(),
        )
        // The settings collector applies the committed list, including any concurrent edits.
        scope.launch {
            try {
                if (settingsRepository.addLearnedTarget(target, activeFilters)) {
                    logRuntime("Added lock-screen scan target from matched advertisement: $mac")
                }
            } catch (error: IOException) {
                logRuntime("Failed to save lock-screen target $mac: ${error.message}")
            } finally {
                synchronized(settingsMutationLock) { pendingTargetAddresses.remove(mac) }
            }
        }
    }

    private fun releaseWakeLockIfHeld() {
        val lock = wakeLock ?: return
        if (!lock.isHeld) {
            return
        }
        runCatching {
            lock.release()
            logRuntime("Released partial WakeLock")
        }.onFailure {
            logRuntime("Failed to release WakeLock: ${it.message}")
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        val manager = getSystemService<NotificationManager>() ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.proxy_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.proxy_notification_channel_description)
            setShowBadge(false)
        }

        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(status: String) {
        if (!started ||
            lifecycleCoordinator.state == ServiceLifecycleCoordinator.State.STOPPING ||
            lifecycleCoordinator.state == ServiceLifecycleCoordinator.State.STOPPED
        ) {
            return
        }
        val manager = getSystemService<NotificationManager>() ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun buildNotification(status: String): android.app.Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, BleProxyForegroundService::class.java).apply {
            action = ProxyServiceController.ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.proxy_notification_title))
            .setContentText(status)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .addAction(0, getString(R.string.stop_proxy), stopPendingIntent)
            .build()
    }

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "ble_proxy_channel"
        internal const val NOTIFICATION_ID = 1100
        private const val SCANNER_STALL_TIMEOUT_MS = 45_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L
        private const val WAKE_LOCK_RENEWAL_INTERVAL_MS = 5 * 60 * 1000L
    }

    private fun logRuntime(message: String) {
        ProxyRuntimeState.appendLog(message)
    }
}
