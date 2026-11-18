package local.aichat.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import local.aichat.ui.ChatGreen
import local.aichat.ui.ToolbarGray

@Composable
internal fun MessageComposer(
    value: TextFieldValue,
    change: (TextFieldValue) -> Unit,
    send: () -> Unit,
    focus: FocusRequester,
    busy: Boolean,
    toggleVoice: () -> Unit,
    attach: () -> Unit,
    stickers: () -> Unit,
    panel: ComposerPanel?,
    edit: () -> Unit,
    voice: (@Composable () -> Unit)?,
) {
    HorizontalDivider(thickness = 0.5.dp)
    Row(
        Modifier.fillMaxWidth().background(ToolbarGray).padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(enabled = !busy, onClick = toggleVoice) {
            Icon(
                if (voice == null) Icons.Outlined.GraphicEq else Icons.Outlined.Keyboard,
                contentDescription = if (voice == null) "切换语音" else "切换键盘",
            )
        }
        if (voice != null) {
            Box(
                Modifier.weight(1f)
                    .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(7.dp))
            ) {
                voice()
            }
        } else
            BasicTextField(
                value = value,
                onValueChange = change,
                enabled = !busy,
                modifier =
                    Modifier.weight(1f).focusRequester(focus).onFocusChanged {
                        if (it.isFocused) edit()
                    }.semantics {
                        contentDescription = "消息"
                    },
                textStyle =
                    MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                cursorBrush = SolidColor(ChatGreen),
                maxLines = 5,
                decorationBox = { field ->
                    Box(
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(7.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        field()
                    }
                },
            )
        IconButton(enabled = !busy, onClick = stickers) {
            Icon(
                if (panel == ComposerPanel.Stickers && voice == null) Icons.Outlined.Keyboard else Icons.Outlined.EmojiEmotions,
                contentDescription = if (panel == ComposerPanel.Stickers) "关闭表情" else "表情",
            )
        }
        if (voice == null && value.text.isNotBlank() && panel != ComposerPanel.Attachments)
            Button(
                onClick = send,
                enabled = !busy,
                modifier = Modifier.height(48.dp),
                shape = RoundedCornerShape(7.dp),
                colors =
                    ButtonDefaults.buttonColors(
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) {
                Text("发送")
            }
        if (busy) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
        } else if (voice != null || value.text.isBlank() || panel == ComposerPanel.Attachments) {
            IconButton(onClick = attach) {
                Icon(Icons.Outlined.AddCircleOutline, contentDescription = "附件")
            }
        }
    }
}
