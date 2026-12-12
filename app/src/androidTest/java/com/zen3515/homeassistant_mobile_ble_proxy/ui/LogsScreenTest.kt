package com.zen3515.homeassistant_mobile_ble_proxy.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zen3515.homeassistant_mobile_ble_proxy.ui.theme.HaMobileBleProxyTheme
import org.junit.Rule
import org.junit.Test

class LogsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun fullHistoryStaysLazyAndFilterableWhileNewEventsArrive() {
        val history = List(4_993) { "09:00:00.100 Event $it" } + listOf(
            "09:00:01.100 Server error: BLE advertiser unavailable; dropping raw adv packet",
            "09:00:01.110 Client 10.0.0.2 IO disconnect: Connection reset (last=PING)",
            "09:00:01.120 GATT info: GATT notify descriptor write failed for device",
            "09:00:01.130 GATT info: GATT disconnected from device: status=133 error=133",
            "09:00:01.140 GATT info: GATT disconnected from device: status=0 error=0",
            "09:00:02.100 GATT info: GATT notify data for device",
            "09:00:03.100 Proxy stopped",
        )
        val lines = mutableStateOf(history)
        compose.setContent {
            HaMobileBleProxyTheme {
                LogsScreen(
                    logLines = lines.value,
                    hasCrashReport = false,
                    onViewCrashReport = {},
                    onClearLogs = { lines.value = emptyList() },
                )
            }
        }

        compose.onNodeWithText("Proxy stopped").assertIsDisplayed()
        compose.onNodeWithText("Event 0").assertDoesNotExist()
        compose.onNodeWithContentDescription("Pause log display").performClick()
        compose.runOnIdle { lines.value = history.drop(1) + "09:00:04.100 Proxy started" }
        compose.onNodeWithText("Proxy started").assertDoesNotExist()
        compose.onNodeWithContentDescription("Resume log display").performClick()
        compose.onNodeWithText("Proxy started").assertIsDisplayed()

        compose.onNodeWithText("Errors").performClick()
        waitForText("4 events · Newest first")
        compose.onNodeWithText("GATT info: GATT disconnected from device: status=133 error=133").assertIsDisplayed()
        compose.onNodeWithText("GATT info: GATT disconnected from device: status=0 error=0").assertDoesNotExist()
        compose.onNodeWithText("Proxy started").assertDoesNotExist()
        compose.onNodeWithText("GATT packets").performClick()
        waitForText("GATT info: GATT notify data for device")
        compose.onNodeWithContentDescription("Log options").performClick()
        compose.onNodeWithText("Clear logs").performClick()
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("All events").performClick()
        compose.onNodeWithText("No events yet").assertIsDisplayed()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
