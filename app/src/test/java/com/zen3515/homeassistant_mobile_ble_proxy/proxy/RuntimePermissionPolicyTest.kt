package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.Manifest
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimePermissionPolicyTest {
    private val foregroundScanPermissions = setOf(
        "android.permission.BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_CONNECT",
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    @Test
    fun `runtime location permission begins on Android 6`() {
        assertTrue(RuntimePermissionPolicy.requiredPermissions(Build.VERSION_CODES.LOLLIPOP, bleAdvProxyEnabled = true).isEmpty())
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            RuntimePermissionPolicy.requiredPermissions(Build.VERSION_CODES.M, bleAdvProxyEnabled = true),
        )
    }

    @Test
    fun `tile asks for foreground scan access even when notifications are disabled`() {
        val permissions = RuntimePermissionPolicy.tileStartPermissions(Build.VERSION_CODES.TIRAMISU)
        assertEquals(foregroundScanPermissions, permissions.toSet())
    }

    @Test
    fun `android 11 requests foreground location before background location`() {
        val sdk = Build.VERSION_CODES.R
        val required = RuntimePermissionPolicy.requiredPermissions(sdk, bleAdvProxyEnabled = false)
        val foreground = listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        assertEquals(foreground, RuntimePermissionPolicy.nextRequest(sdk, required))
        assertEquals(
            listOf("android.permission.ACCESS_BACKGROUND_LOCATION"),
            RuntimePermissionPolicy.nextRequest(sdk, required - foreground.toSet()),
        )
        assertEquals(emptyList<String>(), RuntimePermissionPolicy.nextRequest(sdk, emptyList()))
        assertEquals(foreground, RuntimePermissionPolicy.nextRequest(sdk, RuntimePermissionPolicy.tileStartPermissions(sdk)))
    }

    @Test
    fun `android 5 and 10 keep their existing location request behavior`() {
        val lollipop = Build.VERSION_CODES.LOLLIPOP
        assertTrue(RuntimePermissionPolicy.nextRequest(lollipop, RuntimePermissionPolicy.requiredPermissions(lollipop, false)).isEmpty())
        val android10 = Build.VERSION_CODES.Q
        val required = RuntimePermissionPolicy.requiredPermissions(android10, bleAdvProxyEnabled = false)
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, "android.permission.ACCESS_BACKGROUND_LOCATION"),
            RuntimePermissionPolicy.nextRequest(android10, required),
        )
    }

    @Test
    fun `android 12 pairs fine and coarse location when upgrading from approximate access`() {
        assertEquals(
            setOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            RuntimePermissionPolicy.nextRequest(Build.VERSION_CODES.S, listOf(Manifest.permission.ACCESS_FINE_LOCATION)).toSet(),
        )
    }

    @Test
    fun `android 12 plain proxy does not request advertise permission`() {
        val permissions = RuntimePermissionPolicy.requiredPermissions(
            sdkInt = Build.VERSION_CODES.S,
            bleAdvProxyEnabled = false,
        )

        assertEquals(foregroundScanPermissions, permissions.toSet())
    }

    @Test
    fun `android 12 requests advertise permission only after ble adv is enabled`() {
        val permissions = RuntimePermissionPolicy.requiredPermissions(
            sdkInt = Build.VERSION_CODES.S,
            bleAdvProxyEnabled = true,
        )

        assertEquals(foregroundScanPermissions + "android.permission.BLUETOOTH_ADVERTISE", permissions.toSet())
    }

    @Test
    fun `pre android 12 never requests advertise runtime permission`() {
        val permissions = RuntimePermissionPolicy.requiredPermissions(
            sdkInt = Build.VERSION_CODES.R,
            bleAdvProxyEnabled = true,
        )

        assertEquals(
            setOf(Manifest.permission.ACCESS_FINE_LOCATION, "android.permission.ACCESS_BACKGROUND_LOCATION"),
            permissions.toSet(),
        )
    }
}
