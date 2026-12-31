package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class RawAdvertisement(
    val address: Long,
    val rssi: Int,
    val addressType: Int,
    val data: ByteArray,
    val name: String? = null,
) {
    // Signal strength can fluctuate between identical broadcasts. Keep all the
    // payload bytes so distinct readings with the same hash still compare unequal.
    internal fun fingerprint(): RawAdvertisement = copy(rssi = 0, data = data.copyOf())

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawAdvertisement) return false

        return address == other.address &&
            rssi == other.rssi &&
            addressType == other.addressType &&
            data.contentEquals(other.data) &&
            name == other.name
    }

    override fun hashCode(): Int {
        var result = address.hashCode()
        result = 31 * result + rssi
        result = 31 * result + addressType
        result = 31 * result + data.contentHashCode()
        result = 31 * result + name.hashCode()
        return result
    }
}

class BluetoothScanEngine(
    private val context: Context,
    private var managedTargetDevices: List<ManagedTargetDevice>,
    private val onAdvertisement: (RawAdvertisement) -> Unit,
    private val onStateChanged: (RuntimeScannerState) -> Unit,
    private val onProfileChanged: (ScanProfile?) -> Unit = {},
    private val onError: (String) -> Unit,
    private val onLog: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bluetoothManager: BluetoothManager? = context.getSystemService<BluetoothManager>()
    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    // The last seen device for each of the 1024 most recent addresses. Connecting to it keeps its
    // address type (public or random); getRemoteDevice() always makes a public one.
    private val lastSeenDevices = object : LinkedHashMap<String, BluetoothDevice>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BluetoothDevice>) =
            size > MAX_LAST_SEEN_DEVICES
    }

    private val managedTargetDevicesLock = Any()

    @Volatile
    private var scanner: BluetoothLeScanner? = null

    @Volatile
    private var running = false

    private val pauses = BluetoothScanPauses()

    @Volatile
    private var retryAttempt = 0

    @Volatile
    private var shutdown = false

    private var retryJob: Job? = null
    @Volatile
    private var currentMode: ScannerMode = ScannerMode.PASSIVE
    @Volatile
    private var configuredProfile: ScanProfile = ScanProfile.UNLOCKED_BROAD
    @Volatile
    private var activeProfile: ScanProfile? = null
    @Volatile
    private var lastFilterDescription: String = "broad"

    // Android can deliver callbacks after stopScan. A callback belongs to one
    // platform registration, even when only the profile or scan mode changed.
    @Volatile
    private var callback: ScanCallback? = null

    private fun newCallback() = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (callback === this) handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (result in results) {
                if (callback !== this) return
                handleScanResult(result)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            synchronized(this@BluetoothScanEngine) {
                if (shutdown || callback !== this) return
                callback = null
                running = false
                scanner = null
                setActiveProfile(null)
                onStateChanged(RuntimeScannerState.FAILED)
                val failureName = scanFailureName(errorCode)
                onError("BLE scan failed with code $errorCode ($failureName)")
                scheduleScanRetry(errorCode, failureName)
            }
        }
    }

    private fun handleScanResult(result: ScanResult) {
        if (shutdown) return
        runCatching {
            val device = result.device ?: return
            val mac = device.address
            synchronized(lastSeenDevices) { lastSeenDevices[mac] = device }
            val rawPayload = result.scanRecord?.bytes ?: ByteArray(0)
            val payload = sanitizeAdvertisementPayload(rawPayload) ?: return
            onAdvertisement(
                RawAdvertisement(
                    address = ProxyIdentity.macToLong(mac),
                    rssi = result.rssi,
                    addressType = 0,
                    data = payload,
                    name = result.scanRecord?.deviceName,
                ),
            )
        }.onFailure {
            onError("Failed to process BLE scan result: ${it.message}")
        }
    }

    fun lastSeenDevice(macAddress: String): BluetoothDevice? =
        synchronized(lastSeenDevices) { lastSeenDevices[macAddress] }

    @Synchronized
    fun setMode(mode: ScannerMode) {
        if (shutdown) return
        val shouldRestart = running && currentMode != mode
        currentMode = mode
        if (shouldRestart) {
            stop()
            start()
        }
    }

    fun updateManagedTargetDevices(targets: List<ManagedTargetDevice>) {
        synchronized(managedTargetDevicesLock) {
            managedTargetDevices = targets
        }
    }

    fun isRunning(): Boolean = running

    fun currentMode(): ScannerMode = currentMode

    fun currentProfile(): ScanProfile = activeProfile ?: configuredProfile

    /** GATT setup and advertising can overlap. Only the last release may restart scanning. */
    @Synchronized
    internal fun pauseScanning(): BluetoothScanPauseToken {
        val token = pauses.acquire(running)
        if (running) stopPlatformScan()
        return token
    }

    @Synchronized
    internal fun releasePause(token: BluetoothScanPauseToken, hasSubscribers: Boolean): Boolean {
        if (!pauses.release(token) || shutdown || !hasSubscribers) return false
        // Screen lock, target filters and the client-selected mode can change while paused.
        return startInternal(fromRetry = false)
    }

    private fun setActiveProfile(profile: ScanProfile?) {
        activeProfile = profile
        onProfileChanged(profile)
    }

    @Synchronized
    fun restartForProfile(profile: ScanProfile): Boolean {
        if (shutdown) return false
        configuredProfile = profile
        if (!running) {
            return false
        }
        stop()
        return start()
    }

    @Synchronized
    fun start(): Boolean = startInternal(fromRetry = false)

    /** The platform discards registrations when the adapter powers off. Keep subscriber intent. */
    @Synchronized
    internal fun onBluetoothDisabled() {
        if (shutdown || !pauses.canStart) return
        cancelPendingRetry()
        markStartFailed()
    }

    /** Recover after Bluetooth or permissions return without reviving a stopped or paused scan. */
    @Synchronized
    internal fun retryIfAvailable(): Boolean {
        if (shutdown || running || !pauses.canStart || retryJob != null) return false
        if (!hasScanPermissions()) return false
        return startInternal(fromRetry = true)
    }

    private fun hasScanPermissions(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            hasAnyLocationPermission()
        }

    // Callers hold the engine monitor. Always use the latest settings, including on retry.
    private fun startInternal(fromRetry: Boolean): Boolean {
        if (shutdown) return false
        if (!fromRetry) {
            pauses.requested = true
            cancelPendingRetry()
        }
        if (!pauses.canStart) return false
        if (running) return true
        val profile = configuredProfile
        val mode = currentMode

        if (!hasScanPermissions()) {
            onError("Missing permission to scan and read Bluetooth devices")
            onStateChanged(RuntimeScannerState.FAILED)
            return false
        }

        // Permission can change between the check and any adapter call,
        // including isEnabled and getBluetoothLeScanner during a restart.
        return try {
            val localAdapter = adapter
            if (localAdapter == null || !localAdapter.isEnabled) {
                if (fromRetry) return false // Already failed. Wait for Bluetooth without repeating the error.
                onError("Bluetooth adapter is unavailable or disabled")
                onStateChanged(RuntimeScannerState.FAILED)
                return false
            }

            val localScanner = localAdapter.bluetoothLeScanner
            if (localScanner == null) {
                onError("Bluetooth LE scanner not available")
                onStateChanged(RuntimeScannerState.FAILED)
                return false
            }

            if (!hasAnyLocationPermission()) {
                onLog("Location permission not granted; some devices may suppress BLE scan results")
            }
            if (!isLocationServiceEnabled()) {
                onLog("Location service is disabled; some devices may suppress BLE scan results")
            }

            val settings = buildScanSettings(mode)
            val filters = if (profile == ScanProfile.LOCKED_TARGETED) {
                buildPlatformScanFilters(currentManagedTargetDevices()).ifEmpty { null }
            } else {
                null
            }
            onStateChanged(RuntimeScannerState.STARTING)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val waitMs = scanStartWindow(context).reserveOrDelayMs(SystemClock.elapsedRealtime())
                if (waitMs > 0) {
                    onLog("Waiting ${waitMs}ms before starting BLE scan to avoid Android's scan rate limit")
                    scheduleStart(waitMs, fromRetry = false)
                    return false
                }
            }
            val scanModeLabel = when (mode) {
                ScannerMode.PASSIVE -> "low_power"
                ScannerMode.ACTIVE -> "low_latency"
            }
            lastFilterDescription = when (profile) {
                ScanProfile.UNLOCKED_BROAD -> "unlocked-broad"
                ScanProfile.LOCKED_TARGETED -> "locked-targeted"
                ScanProfile.LOCKED_BROAD_FALLBACK -> "locked-broad-fallback"
            }
            onLog(
                "BLE scan profile: profile=${profile.name}, " +
                    "mode=${mode.name.lowercase()}, scan_mode=$scanModeLabel, filter_mode=$lastFilterDescription",
            )
            when (profile) {
                ScanProfile.UNLOCKED_BROAD -> {
                    onLog("BLE scan using broad discovery in unlocked foreground profile")
                }
                ScanProfile.LOCKED_TARGETED -> {
                    if (filters == null) {
                        onLog("BLE scan requested locked targeted profile without platform-eligible managed targets; falling back to broad scan")
                    } else {
                        onLog("BLE scan using ${filters.size} managed target platform filter(s)")
                    }
                }
                ScanProfile.LOCKED_BROAD_FALLBACK -> {
                    onLog("BLE scan running in locked broad fallback; Android may suppress broad scanning while locked")
                }
            }
            val registration = newCallback()
            callback = registration
            localScanner.startScan(filters, settings, registration)
            if (callback !== registration) return false
            onLog("BLE scan started with callback delivery")
            scanner = localScanner
            running = true
            setActiveProfile(
                if (profile == ScanProfile.LOCKED_TARGETED && filters == null) {
                    ScanProfile.LOCKED_BROAD_FALLBACK
                } else {
                    profile
                },
            )
            retryAttempt = 0
            onStateChanged(RuntimeScannerState.RUNNING)
            if (fromRetry) {
                onLog("BLE scan restarted after failure")
            }
            true
        } catch (denied: SecurityException) {
            markStartFailed()
            onError("Bluetooth scan permission denied: ${denied.message}")
            false
        } catch (error: RuntimeException) {
            markStartFailed()
            val detail = error.message ?: error.javaClass.simpleName
            onError("Failed to start BLE scan: $detail")
            scheduleScanRetry(START_SCAN_FAILED_ERROR_CODE, "START_SCAN_EXCEPTION")
            false
        }
    }

    private fun markStartFailed() {
        callback = null
        running = false
        scanner = null
        setActiveProfile(null)
        onStateChanged(RuntimeScannerState.FAILED)
    }

    @Synchronized
    fun stop() {
        pauses.requested = false
        stopPlatformScan()
    }

    private fun stopPlatformScan() {
        retryAttempt = 0
        cancelPendingRetry()
        val registration = callback
        callback = null
        if (!running) {
            scanner = null
            setActiveProfile(null)
            onStateChanged(RuntimeScannerState.STOPPED)
            return
        }

        onStateChanged(RuntimeScannerState.STOPPING)
        val scanPermissionGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            hasAnyLocationPermission()
        }
        if (!scanPermissionGranted) {
            onLog("Skipping stopScan because Bluetooth scan permission is not granted")
        } else if (registration != null) {
            runCatching {
                scanner?.stopScan(registration)
            }.onFailure {
                onError("Failed to stop BLE scan: ${it.message}")
            }
        }

        scanner = null
        running = false
        setActiveProfile(null)
        onStateChanged(RuntimeScannerState.STOPPED)
    }

    @Synchronized
    fun shutdown() {
        if (shutdown) return
        shutdown = true
        stop()
        scope.cancel()
    }

    private fun scheduleScanRetry(errorCode: Int, failureName: String) {
        if (shutdown || !pauses.canStart) {
            return
        }

        if (retryJob != null) return
        retryAttempt += 1
        onLog(
            "Retrying BLE scan in ${SCAN_FAILED_RETRY_DELAY_MS}ms " +
                "after $failureName (code=$errorCode, attempt=$retryAttempt)",
        )
        scheduleStart(SCAN_FAILED_RETRY_DELAY_MS, fromRetry = true)
    }

    private fun scheduleStart(delayMs: Long, fromRetry: Boolean) {
        retryJob = scope.launch {
            delay(delayMs.milliseconds)
            synchronized(this@BluetoothScanEngine) {
                if (retryJob !== coroutineContext[Job]) return@launch
                retryJob = null
                if (shutdown || !pauses.canStart || running) return@launch
                startInternal(fromRetry)
            }
        }
    }

    private fun cancelPendingRetry() {
        retryJob?.cancel()
        retryJob = null
    }

    private fun scanFailureName(errorCode: Int): String {
        return when (errorCode) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "SCAN_FAILED_ALREADY_STARTED"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "SCAN_FAILED_APPLICATION_REGISTRATION_FAILED"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "SCAN_FAILED_INTERNAL_ERROR"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "SCAN_FAILED_FEATURE_UNSUPPORTED"
            else -> "UNKNOWN_ERROR"
        }
    }

    private fun hasAnyLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun isLocationServiceEnabled(): Boolean {
        val manager = context.getSystemService<LocationManager>() ?: return false
        return LocationManagerCompat.isLocationEnabled(manager)
    }

    private fun buildScanSettings(mode: ScannerMode): ScanSettings {
        val scanMode = when (mode) {
            ScannerMode.PASSIVE -> ScanSettings.SCAN_MODE_LOW_POWER
            ScannerMode.ACTIVE -> ScanSettings.SCAN_MODE_LOW_LATENCY
        }
        return ScanSettings.Builder()
            .setScanMode(scanMode)
            .setReportDelay(0)
            .build()
    }

    private fun currentManagedTargetDevices(): List<ManagedTargetDevice> {
        return synchronized(managedTargetDevicesLock) { managedTargetDevices }
    }

    private fun buildPlatformScanFilters(targets: List<ManagedTargetDevice>): List<ScanFilter> {
        return LockScreenFilter.forTargets(targets).map { selector ->
            when (selector) {
                is LockScreenFilter.Address -> ScanFilter.Builder().setDeviceAddress(selector.mac).build()
                is LockScreenFilter.Name -> ScanFilter.Builder().setDeviceName(selector.name).build()
            }
        }
    }

    private fun sanitizeAdvertisementPayload(raw: ByteArray): ByteArray? {
        if (raw.isEmpty()) {
            return raw
        }

        val output = ByteArrayOutputStream(MAX_RAW_ADVERTISEMENT_LENGTH)
        var index = 0
        while (index < raw.size) {
            val length = raw[index].toInt() and 0xFF
            if (length == 0) {
                // Zero-length AD structure indicates end-of-data/padding.
                break
            }

            val next = index + 1 + length
            if (next > raw.size) {
                // Malformed payload from platform scanner.
                return null
            }
            if (next > MAX_RAW_ADVERTISEMENT_LENGTH) {
                // ESPHome proxy payload supports up to 62 bytes total.
                break
            }

            output.write(raw, index, next - index)
            index = next
        }

        return output.toByteArray()
    }

    companion object {
        private var scanStarts: ScanStartWindow? = null

        // Android tracks recent registrations even across app process restarts.
        // Persist only five elapsed times and the boot count, never device data.
        @RequiresApi(Build.VERSION_CODES.N)
        @Synchronized
        private fun scanStartWindow(context: Context): ScanStartWindow {
            scanStarts?.let { return it }
            val boot = try {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            } catch (_: SecurityException) {
                -1
            }
            val window = if (boot < 0) {
                ScanStartWindow()
            } else {
                val prefs = context.getSharedPreferences("ble_scan_timing", Context.MODE_PRIVATE)
                ScanStartWindow(boot, prefs.getString("starts", null)) { history ->
                    prefs.edit { putString("starts", history) }
                }
            }
            scanStarts = window
            return window
        }

        private const val MAX_LAST_SEEN_DEVICES = 1024

        fun platformEligibleTargetCount(targets: List<ManagedTargetDevice>): Int =
            LockScreenFilter.forTargets(targets).size

        private const val MAX_RAW_ADVERTISEMENT_LENGTH = 62
        private const val SCAN_FAILED_RETRY_DELAY_MS = 5_000L
        private const val START_SCAN_FAILED_ERROR_CODE = -1
    }
}
