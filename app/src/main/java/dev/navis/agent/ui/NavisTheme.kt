package dev.navis.agent.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// 常驻彩色背景上以墨蓝区分操作与正文，保留深浅主题对比度。
private val Day = lightColorScheme(
    primary = Color(0xFF315BA9), onPrimary = Color.White,
    primaryContainer = Color(0xFFDFEBFF), onPrimaryContainer = Color(0xFF17458F),
    secondary = Color(0xFF3C455A), onSecondary = Color.White,
    secondaryContainer = Color(0xFFEDEAF2), onSecondaryContainer = Color(0xFF2A2631),
    tertiary = Color(0xFF247454),
    background = Color(0xFFFAFBFE), onBackground = Color(0xFF162035),
    surface = Color.White, onSurface = Color(0xFF162035),
    surfaceContainer = Color(0xFFF0EEF4), surfaceContainerLow = Color(0xFFFAF9FC),
    surfaceContainerHigh = Color(0xFFEDEBF1), surfaceVariant = Color(0xFFEEF2F8),
    onSurfaceVariant = Color(0xFF47546A), outline = Color(0xFF67768D),
    outlineVariant = Color(0xFFE4E9F2), error = Color(0xFFB63446)
)
private val Night = darkColorScheme(
    primary = Color(0xFFADC9FF), onPrimary = Color(0xFF002E67),
    primaryContainer = Color(0xFF233E63), onPrimaryContainer = Color(0xFFDCEBFF),
    secondary = Color(0xFFCBC4DA), onSecondary = Color(0xFF292434),
    secondaryContainer = Color(0xFF38343F), onSecondaryContainer = Color(0xFFE2DDEB),
    tertiary = Color(0xFF82D9AE),
    background = Color(0xFF0F1420), onBackground = Color(0xFFF4F1F9),
    surface = Color(0xFF1D2535), onSurface = Color(0xFFF4F1F9),
    surfaceContainer = Color(0xFF2D2A35), surfaceContainerLow = Color(0xFF26242C),
    surfaceContainerHigh = Color(0xFF37343D), surfaceVariant = Color(0xFF293347),
    onSurfaceVariant = Color(0xFFC3CCDE), outline = Color(0xFF9992A8),
    outlineVariant = Color(0xFF38353F), error = Color(0xFFFFA9AF)
)

@Composable
fun NavisTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Night else Day,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp),
            large = RoundedCornerShape(20.dp), extraLarge = RoundedCornerShape(26.dp)
        ),
        content = content
    )
}
