package com.zen3515.homeassistant_mobile_ble_proxy.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.zen3515.homeassistant_mobile_ble_proxy.MainActivity
import org.junit.Rule
import org.junit.Test

class ConfigurationNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun unsavedFilterSurvivesRecreationAndCanBeDiscarded() {
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Proxy configuration").performClick()
        compose.onNodeWithText("Advertisement filters").performScrollTo().performClick()
        compose.onNodeWithText("Add rule").performClick()
        compose.onNodeWithText("Name regex").performTextReplacement("[")
        compose.activityRule.scenario.recreate()

        compose.onNodeWithText("Enter a valid regular expression.").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Discard").performClick()

        compose.onNodeWithText("Proxy configuration").assertIsDisplayed().performClick()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Proxy configuration").assertIsDisplayed()
    }
}
