package com.zen3515.homeassistant_mobile_ble_proxy.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val defaults = Typography()
val Typography = defaults.copy(
    displaySmall = defaults.displaySmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-1.2).sp),
    headlineMedium = defaults.headlineMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.9).sp),
    titleLarge = defaults.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
    titleMedium = defaults.titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
    bodyMedium = defaults.bodyMedium.copy(letterSpacing = 0.sp),
)
