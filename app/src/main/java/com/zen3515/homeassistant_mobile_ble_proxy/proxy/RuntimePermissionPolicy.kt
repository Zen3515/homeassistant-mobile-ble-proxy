package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Builds the runtime permission request without expanding plain-proxy permissions. */
object RuntimePermissionPolicy {
    // Both lists are guarded by the supplied SDK level so the same policy can be tested on the JVM.
    // A tile start needs BLE scan access even when notification permission was declined.
    @SuppressLint("InlinedApi")
    fun tileStartPermissions(sdkInt: Int): List<String> = buildList {
        if (sdkInt >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    @SuppressLint("InlinedApi")
    fun requiredPermissions(
        sdkInt: Int,
        bleAdvProxyEnabled: Boolean,
    ): List<String> = buildList {
        // Android 5 grants manifest permissions during installation.
        if (sdkInt < Build.VERSION_CODES.M) return@buildList
        addAll(tileStartPermissions(sdkInt))
        if (sdkInt >= Build.VERSION_CODES.S && bleAdvProxyEnabled) {
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (sdkInt in Build.VERSION_CODES.Q..Build.VERSION_CODES.R) {
            add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    internal fun missingTileStartPermissions(context: Context) =
        permissionsToRequest(context, tileStartPermissions(Build.VERSION.SDK_INT))

    internal fun permissionsToRequest(context: Context, required: List<String>): List<String> {
        val missing = required.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        return nextRequest(Build.VERSION.SDK_INT, missing)
    }

    internal fun nextRequest(sdkInt: Int, missing: List<String>): List<String> {
        if (Manifest.permission.ACCESS_FINE_LOCATION !in missing) return missing
        return when {
            // Android 11 ignores a request combining foreground and background location.
            sdkInt == Build.VERSION_CODES.R -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            // Android 12+ requires both permissions even when upgrading from approximate location.
            sdkInt >= Build.VERSION_CODES.S -> (missing + Manifest.permission.ACCESS_COARSE_LOCATION).distinct()
            else -> missing
        }
    }
}
