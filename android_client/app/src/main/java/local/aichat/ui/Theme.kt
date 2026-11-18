package local.aichat.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF087D49),
    background = Color(0xFFF0F1F2),
    onBackground = Color(0xFF191B1A),
    surface = Color.White,
    surfaceContainer = Color(0xFFF6F7F7),
    surfaceContainerHigh = Color(0xFFEFF1F1),
    surfaceContainerHighest = Color(0xFFE6EAEA),
    surfaceVariant = Color(0xFFF0F2F2),
    secondaryContainer = Color(0xFFC8EBD7),
    onSecondaryContainer = Color(0xFF194B33),
    tertiary = Color(0xFF415C7B),
    tertiaryContainer = Color(0xFFE7EFF6),
    onTertiaryContainer = Color(0xFF263F55),
    onSurface = Color(0xFF191B1A),
    onSurfaceVariant = Color(0xFF606766),
    outlineVariant = Color(0xFFDDE2E1),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF84D0A7),
    onPrimary = Color(0xFF123526),
    background = Color(0xFF171B1C),
    onBackground = Color(0xFFE8ECEB),
    surface = Color(0xFF202526),
    surfaceContainer = Color(0xFF242A2B),
    surfaceContainerHigh = Color(0xFF2D3536),
    surfaceContainerHighest = Color(0xFF384142),
    surfaceVariant = Color(0xFF2B3434),
    secondaryContainer = Color(0xFF28523F),
    onSecondaryContainer = Color(0xFFD9F3E4),
    tertiary = Color(0xFFAACBE9),
    tertiaryContainer = Color(0xFF2D4052),
    onTertiaryContainer = Color(0xFFDDECF8),
    onSurface = Color(0xFFE8ECEB),
    onSurfaceVariant = Color(0xFFB8C2C0),
    outlineVariant = Color(0xFF44504F),
)

@Composable
fun ChatTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
    content = content,
)
