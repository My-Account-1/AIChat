package local.aichat.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ChatGreen = Color(0xFF07A856)
val PageGray = Color(0xFFEDEDED)
val ToolbarGray = Color(0xFFF7F7F7)
val OutgoingBubble = Color(0xFFB9EBA7)

@Composable
fun ChatTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme =
            lightColorScheme(
                primary = ChatGreen,
                background = PageGray,
                surface = Color.White,
                onSurface = Color(0xFF191919),
                onSurfaceVariant = Color(0xFF737373),
                outlineVariant = Color(0xFFE6E6E6),
            ),
        content = content,
    )
}
