package local.aichat.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ChatGreen = Color(0xFF087D49)
val PageGray = Color(0xFFEEF0EE)
val ToolbarGray = Color(0xFFF7F8F7)
val OutgoingBubble = Color(0xFFBDEBCB)

@Composable
fun ChatTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme =
            lightColorScheme(
                primary = ChatGreen,
                background = PageGray,
                surface = Color.White,
                surfaceContainer = Color(0xFFF3F5F3),
                surfaceContainerHigh = Color(0xFFEEF2EF),
                surfaceContainerHighest = Color(0xFFE6EBE7),
                surfaceVariant = Color(0xFFE7EBE8),
                secondaryContainer = Color(0xFFD6EFDE),
                onSecondaryContainer = Color(0xFF174B31),
                onSurface = Color(0xFF191919),
                onSurfaceVariant = Color(0xFF737373),
                outlineVariant = Color(0xFFE6E6E6),
            ),
        content = content,
    )
}
