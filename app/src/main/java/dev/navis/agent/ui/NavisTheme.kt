package dev.navis.agent.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// 纸面、墨色与指针紫。背景与内容层只用明度区分，避免依赖投影。
private val Day = lightColorScheme(
    primary = Color(0xFF6543CB), onPrimary = Color.White,
    primaryContainer = Color(0xFFEFE9FF), onPrimaryContainer = Color(0xFF5232AB),
    secondary = Color(0xFF575163), onSecondary = Color.White,
    secondaryContainer = Color(0xFFEDEAF2), onSecondaryContainer = Color(0xFF2A2631),
    tertiary = Color(0xFF247454),
    background = Color(0xFFF7F6F9), onBackground = Color(0xFF211F28),
    surface = Color.White, onSurface = Color(0xFF211F28),
    surfaceContainer = Color(0xFFF0EEF4), surfaceContainerLow = Color(0xFFFAF9FC),
    surfaceContainerHigh = Color(0xFFEDEBF1), surfaceVariant = Color(0xFFF2F0F6),
    onSurfaceVariant = Color(0xFF6E6879), outline = Color(0xFF858090),
    outlineVariant = Color(0xFFE5E2EA), error = Color(0xFFB63446)
)
private val Night = darkColorScheme(
    primary = Color(0xFFC6B3FF), onPrimary = Color(0xFF311971),
    primaryContainer = Color(0xFF382B56), onPrimaryContainer = Color(0xFFE6DBFF),
    secondary = Color(0xFFCBC4DA), onSecondary = Color(0xFF292434),
    secondaryContainer = Color(0xFF38343F), onSecondaryContainer = Color(0xFFE2DDEB),
    tertiary = Color(0xFF82D9AE),
    background = Color(0xFF141318), onBackground = Color(0xFFF4F1F9),
    surface = Color(0xFF201F26), onSurface = Color(0xFFF4F1F9),
    surfaceContainer = Color(0xFF2D2A35), surfaceContainerLow = Color(0xFF26242C),
    surfaceContainerHigh = Color(0xFF37343D), surfaceVariant = Color(0xFF2B2833),
    onSurfaceVariant = Color(0xFFBAB4C6), outline = Color(0xFF9992A8),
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
        content = {
            // A service overlay or translucent dialog has no parent Material Surface.
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, content = content)
        }
    )
}
