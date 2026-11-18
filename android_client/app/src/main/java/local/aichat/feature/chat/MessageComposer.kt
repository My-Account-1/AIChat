package local.aichat.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
) {
    HorizontalDivider(thickness = 0.5.dp)
    Row(
        Modifier.fillMaxWidth().background(ToolbarGray).padding(horizontal = 9.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = value,
            onValueChange = change,
            modifier =
                Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "消息" },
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
        Button(
            onClick = send,
            enabled = value.text.isNotBlank(),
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
    }
}
