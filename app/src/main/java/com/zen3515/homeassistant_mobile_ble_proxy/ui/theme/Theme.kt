package com.zen3515.homeassistant_mobile_ble_proxy.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val Light = lightColorScheme(
    primary = Color(0xFF6240C8), onPrimary = Color.White,
    primaryContainer = Color(0xFFEBE4FF), onPrimaryContainer = Color(0xFF392077),
    secondary = Color(0xFF605573), onSecondary = Color.White,
    secondaryContainer = Color(0xFFECE6F8), onSecondaryContainer = Color(0xFF362D46),
    tertiary = Color(0xFF55439A), tertiaryContainer = Color(0xFFE9E2FF),
    background = Color(0xFFF9F8FC), onBackground = Color(0xFF201D28),
    surface = Color.White, onSurface = Color(0xFF201D28),
    surfaceVariant = Color(0xFFEFECF4), onSurfaceVariant = Color(0xFF5F596A),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFAF9FC),
    surfaceContainer = Color(0xFFF3F0F7), surfaceContainerHigh = Color(0xFFEFEAF4),
    surfaceContainerHighest = Color(0xFFE9E4F0), surfaceTint = Color(0xFF6240C8),
    outline = Color(0xFF81798C), outlineVariant = Color(0xFFDFD9E7),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFC9B5FF), onPrimary = Color(0xFF35136F),
    primaryContainer = Color(0xFF38275C), onPrimaryContainer = Color(0xFFEADEFF),
    secondary = Color(0xFFCCC2DB), secondaryContainer = Color(0xFF37303F),
    onSecondaryContainer = Color(0xFFECE3F6),
    tertiary = Color(0xFFCBB9FF), tertiaryContainer = Color(0xFF423260),
    background = Color(0xFF101015), onBackground = Color(0xFFF5F2FA),
    surface = Color(0xFF1B1921), onSurface = Color(0xFFF5F2FA),
    surfaceVariant = Color(0xFF29252F), onSurfaceVariant = Color(0xFFC3BBCD),
    surfaceContainerLowest = Color(0xFF101015), surfaceContainerLow = Color(0xFF1B1921),
    surfaceContainer = Color(0xFF221F28), surfaceContainerHigh = Color(0xFF2A2631),
    surfaceContainerHighest = Color(0xFF33303A), surfaceTint = Color(0xFFC9B5FF),
    outline = Color(0xFF9B92A6), outlineVariant = Color(0xFF423C4C),
)

@Composable
fun HaMobileBleProxyTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) Dark else Light,
        typography = Typography,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(22.dp),
            extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
}
