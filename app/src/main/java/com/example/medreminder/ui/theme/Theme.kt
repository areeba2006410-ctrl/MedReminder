package com.example.medreminder.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

private val PurpleWhiteColors = lightColorScheme(
    primary = Purple40,
    onPrimary = White,
    primaryContainer = PurpleContainer,
    onPrimaryContainer = PurpleDark,
    secondary = OnSurfaceMuted,
    onSecondary = White,
    secondaryContainer = LavenderDark,
    onSecondaryContainer = Color(0xFF1D192B),
    tertiary = Color(0xFF7D5260),
    onTertiary = White,
    tertiaryContainer = Color(0xFFFFD8E4),
    onTertiaryContainer = Color(0xFF31111D),
    error = ErrorRed,
    onError = White,
    errorContainer = ErrorContainer,
    onErrorContainer = Color(0xFF410E0B),
    background = White,
    onBackground = OnSurfaceText,
    surface = White,
    onSurface = OnSurfaceText,
    surfaceVariant = Lavender,
    onSurfaceVariant = OnSurfaceMuted,
    outline = OutlinePurple,
    surfaceContainerLowest = White,
    surfaceContainerLow = White,
    surfaceContainer = Lavender,
    surfaceContainerHigh = Lavender,
    surfaceContainerHighest = LavenderDark
)

@Immutable
data class StatusColors(
    val taken: Color,
    val skipped: Color,
    val due: Color,
    val missed: Color
)

@Composable
fun statusColors() = StatusColors(
    taken = TakenGreen,
    skipped = SkippedAmber,
    due = MaterialTheme.colorScheme.primary,
    missed = MaterialTheme.colorScheme.error
)

@Composable
fun MedReminderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PurpleWhiteColors,
        typography = Typography,
        shapes = AppShapes,
        content = content
    )
}