package com.zen3515.homeassistant_mobile_ble_proxy.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.ProxyRuntimeSnapshot
import com.zen3515.homeassistant_mobile_ble_proxy.proxy.TileStartFailure
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

class TileStartFailureTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun errorCanArriveChangeAndClearWhileFailureIsVisible() {
        val runtime = MutableStateFlow(ProxyRuntimeSnapshot())
        compose.setContent {
            Column { TileStartFailure(runtime, onRetry = {}, onClose = {}) }
        }
        compose.onNodeWithText("Retry").assertIsDisplayed()

        compose.runOnIdle { runtime.value = ProxyRuntimeSnapshot(lastError = "First failure") }
        compose.onNodeWithText("First failure").assertIsDisplayed()

        compose.runOnIdle { runtime.value = ProxyRuntimeSnapshot(lastError = "Updated failure") }
        compose.onNodeWithText("First failure").assertDoesNotExist()
        compose.onNodeWithText("Updated failure").assertIsDisplayed()

        compose.runOnIdle { runtime.value = ProxyRuntimeSnapshot() }
        compose.onNodeWithText("Updated failure").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }
}
