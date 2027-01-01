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

// Keep controls pale and reserve the deeper lavender for legible text and icons.
private val Day = lightColorScheme(
    primary = Color(0xFF6A509A), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCCBFA), onPrimaryContainer = Color(0xFF402965),
    secondary = Color(0xFF575163), onSecondary = Color.White,
    secondaryContainer = Color(0xFFEEE6FC), onSecondaryContainer = Color(0xFF503874),
    tertiary = Color(0xFF775CA1),
    background = Color(0xFFF9F7FC), onBackground = Color(0xFF211F28),
    surface = Color.White, onSurface = Color(0xFF211F28),
    surfaceContainer = Color(0xFFF1EEF6), surfaceContainerLow = Color(0xFFF6F1FD),
    surfaceContainerHigh = Color(0xFFEDE8F3), surfaceVariant = Color(0xFFF4EFFB),
    onSurfaceVariant = Color(0xFF676073), outline = Color(0xFF797085),
    outlineVariant = Color(0xFFE5DBF3), error = Color(0xFFB63446)
)
private val Night = darkColorScheme(
    primary = Color(0xFFD6C1F7), onPrimary = Color(0xFF321D52),
    primaryContainer = Color(0xFFCBB5F0), onPrimaryContainer = Color(0xFF2D1E47),
    secondary = Color(0xFFCBC4DA), onSecondary = Color(0xFF292434),
    secondaryContainer = Color(0xFF403352), onSecondaryContainer = Color(0xFFECDDFF),
    tertiary = Color(0xFFCDB9EC),
    background = Color(0xFF141318), onBackground = Color(0xFFF4F1F9),
    surface = Color(0xFF201F26), onSurface = Color(0xFFF4F1F9),
    surfaceContainer = Color(0xFF2D2A35), surfaceContainerLow = Color(0xFF292431),
    surfaceContainerHigh = Color(0xFF37343D), surfaceVariant = Color(0xFF2B2833),
    onSurfaceVariant = Color(0xFFBAB4C6), outline = Color(0xFF9992A8),
    outlineVariant = Color(0xFF463D53), error = Color(0xFFFFA9AF)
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
