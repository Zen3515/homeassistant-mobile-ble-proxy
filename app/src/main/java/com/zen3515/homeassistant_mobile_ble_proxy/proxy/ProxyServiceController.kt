package com.zen3515.homeassistant_mobile_ble_proxy.proxy

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import androidx.core.content.ContextCompat

object ProxyServiceController {
    const val ACTION_START = "com.zen3515.homeassistant_mobile_ble_proxy.action.START_PROXY"
    const val ACTION_STOP = "com.zen3515.homeassistant_mobile_ble_proxy.action.STOP_PROXY"

    internal const val EXTRA_TILE_START_RESULT = "tile_start_result"

    fun start(context: Context, onForeground: ((Boolean) -> Unit)? = null) {
        CrashDiagnostics.recordLifecycle("controller request=start")
        val intent = Intent(context, BleProxyForegroundService::class.java).apply {
            action = ACTION_START
            if (onForeground != null) {
                val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        onForeground(resultCode == Activity.RESULT_OK)
                    }
                }
                putExtra(EXTRA_TILE_START_RESULT, receiver)
            }
        }
        runCatching {
            checkNotNull(ContextCompat.startForegroundService(context, intent)) { "Proxy service unavailable" }
        }.onFailure { error ->
            val detail = error.message ?: error.javaClass.simpleName
            CrashDiagnostics.recordLifecycle(
                "controller start-failed type=${error.javaClass.simpleName}",
            )
            ProxyRuntimeState.setError("Unable to request proxy start: $detail")
            ProxyRuntimeState.appendLog("Unable to request proxy start: $detail")
            onForeground?.invoke(false)
        }
    }

    fun stop(context: Context) {
        CrashDiagnostics.recordLifecycle("controller request=stop")
        val intent = Intent(context, BleProxyForegroundService::class.java)
        runCatching {
            context.stopService(intent)
        }.onFailure { error ->
            val detail = error.message ?: error.javaClass.simpleName
            CrashDiagnostics.recordLifecycle(
                "controller stop-failed type=${error.javaClass.simpleName}",
            )
            ProxyRuntimeState.setError("Unable to request proxy stop: $detail")
            ProxyRuntimeState.appendLog("Unable to request proxy stop: $detail")
        }
    }
}
