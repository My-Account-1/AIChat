package local.aichat.feature.moments

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.UUID
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.Friend

@Composable
internal fun MomentCommentBar(
    postId: String,
    target: String?,
    friends: List<Friend>,
    model: AppViewModel,
    busy: Boolean,
    send: (String, String, Set<String>) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var mentions by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var pick by rememberSaveable { mutableStateOf(false) }
    var id by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var eligible by remember { mutableStateOf<Set<String>?>(null) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    val selected = friends.filter { it.id in mentions }
    val label = target?.let { "回复 $it" } ?: "写评论"
    val canSend = !busy && text.isNotBlank() && !pick
    fun submit() {
        if (canSend) send(id, text.trim(), selected.map(Friend::id).toSet())
    }
    LaunchedEffect(pick, postId) {
        if (pick) {
            try {
                eligible = model.momentMentionable(postId)
            } catch (error: IOException) {
                model.showError((error as? ApiException)?.message ?: "暂时无法读取可提及的好友")
                pick = false
            }
        } else {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    HorizontalDivider()
    Column(
        Modifier.fillMaxWidth().background(colors.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 5.dp),
    ) {
        if (selected.isNotEmpty()) {
            Text(
                selected.joinToString("  ") { "@${it.displayName}" },
                modifier = Modifier.padding(start = 8.dp, top = 3.dp),
                color = colors.tertiary,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                value = text,
                onValueChange = {
                    text = it.take(4000)
                    id = UUID.randomUUID().toString()
                },
                enabled = !busy,
                modifier = Modifier.weight(1f).focusRequester(focus)
                    .semantics { contentDescription = label },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                minLines = 1,
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                decorationBox = { field ->
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .background(colors.surface, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (text.isEmpty()) {
                            Text(label, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        field()
                    }
                },
            )
            if (friends.isNotEmpty()) {
                IconButton(
                    onClick = { eligible = null; keyboard?.hide(); pick = true },
                    enabled = !busy && !pick,
                ) {
                    if (pick && eligible == null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Outlined.AlternateEmail, contentDescription = "提及好友")
                }
            }
            TextButton(onClick = ::submit, enabled = canSend) { Text("发送") }
        }
    }
    val allowed = eligible
    if (pick && allowed != null) {
        MomentPeopleDialog(
            title = "提及好友",
            friends = friends.filter { it.id in allowed },
            initial = mentions.filter { it in allowed },
            dismiss = { pick = false },
            confirm = {
                mentions = it
                id = UUID.randomUUID().toString()
                pick = false
            },
        )
    }
}
