package local.aichat.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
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
import androidx.compose.ui.unit.dp

@Composable
internal fun MessageComposer(
    value: TextFieldState,
    change: InputTransformation,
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
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 4.dp, vertical = 6.dp),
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
                state = value,
                inputTransformation = change,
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
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                decorator = TextFieldDecorator { field ->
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
        if (voice == null && value.text.isNotBlank() && !busy)
            Button(
                onClick = send,
                enabled = !busy,
                modifier = Modifier.height(48.dp),
                shape = RoundedCornerShape(7.dp),
                colors =
                    ButtonDefaults.buttonColors(
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Text("发送", maxLines = 1)
            }
        if (busy) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
        } else {
            IconButton(onClick = attach) {
                Icon(Icons.Outlined.AddCircleOutline, contentDescription = "附件")
            }
        }
    }
}
