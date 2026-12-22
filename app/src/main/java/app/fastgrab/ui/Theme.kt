package app.fastgrab.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFF1D5BFF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE6FF),
    onPrimaryContainer = Color(0xFF0B2A80),
    secondaryContainer = Color(0xFFDCE6FF),
    onSecondaryContainer = Color(0xFF0B2A80),
    background = Color(0xFFF2F4F8),
    onBackground = Color(0xFF121822),
    surface = Color(0xFFF2F4F8),
    onSurface = Color(0xFF121822),
    surfaceVariant = Color(0xFFDDE3EC),
    onSurfaceVariant = Color(0xFF515C6D),
    surfaceContainerLow = Color.White,
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFE7ECF3),
    outline = Color(0xFF8590A2),
    outlineVariant = Color(0xFFD3DAE4),
    error = Color(0xFFBA2A22),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF8AAEFF),
    onPrimary = Color(0xFF06215F),
    primaryContainer = Color(0xFF1C3A85),
    onPrimaryContainer = Color(0xFFDCE6FF),
    secondaryContainer = Color(0xFF1C3A85),
    onSecondaryContainer = Color(0xFFDCE6FF),
    background = Color(0xFF0E1218),
    onBackground = Color(0xFFE6EAF1),
    surface = Color(0xFF0E1218),
    onSurface = Color(0xFFE6EAF1),
    surfaceVariant = Color(0xFF2B3442),
    onSurfaceVariant = Color(0xFFA6B1C2),
    surfaceContainerLow = Color(0xFF181E28),
    surfaceContainer = Color(0xFF181E28),
    surfaceContainerHigh = Color(0xFF1E2531),
    surfaceContainerHighest = Color(0xFF28313F),
    outline = Color(0xFF7A8699),
    outlineVariant = Color(0xFF2F3948),
    error = Color(0xFFFF9C92),
)

@Composable
fun FastGrabTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) Dark else Light, content = content)
}
