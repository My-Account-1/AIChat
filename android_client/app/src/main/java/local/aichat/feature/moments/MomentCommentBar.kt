package local.aichat.feature.moments

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.UUID
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.ChatDraft
import local.aichat.data.Friend
import local.aichat.ui.MentionPicker
import local.aichat.ui.MentionOption
import local.aichat.ui.rememberDraftInput
import local.aichat.ui.showDraft
import org.json.JSONObject

private val DraftSaver = listSaver(
    save = { draft: ChatDraft -> listOf(draft.text, draft.links().toString()) },
    restore = { ChatDraft.from(it[0], JSONObject(it[1])) },
)

@Composable
internal fun MomentCommentBar(
    postId: String,
    target: String?,
    friends: List<Friend>,
    model: AppViewModel,
    busy: Boolean,
    limit: Int,
    send: (String, String, Set<String>) -> Unit,
) {
    var draft by rememberSaveable(stateSaver = DraftSaver) { mutableStateOf(ChatDraft()) }
    val editor = rememberSaveable(saver = TextFieldState.Saver) {
        TextFieldState(draft.text, TextRange(draft.text.length))
    }
    var pick by remember { mutableStateOf(false) }
    var id by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var eligible by remember { mutableStateOf<Set<String>?>(null) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    val label = target?.let { "回复 $it" } ?: "写评论"
    val canSend = !busy && draft.text.isNotBlank() && !pick

    fun submit() {
        if (canSend) send(id, draft.text.trim(), draft.mentions.map { it.roleId }.toSet())
    }

    fun chooseMention() {
        eligible = null
        keyboard?.hide()
        pick = true
    }

    val input = rememberDraftInput(limit) { change ->
        draft = draft.edit(change.changes)
        id = UUID.randomUUID().toString()
        if (friends.isNotEmpty() && change.opensMention) chooseMention()
    }

    LaunchedEffect(pick, postId) {
        if (!pick) {
            focus.requestFocus()
            keyboard?.show()
        } else {
            try {
                eligible = model.momentMentionable(postId)
            } catch (error: IOException) {
                model.showError((error as? ApiException)?.message ?: "暂时无法读取可提及的好友")
                pick = false
            }
        }
    }
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                state = editor,
                inputTransformation = input,
                enabled = !busy,
                modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = label },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                onKeyboardAction = { submit() },
                decorator = TextFieldDecorator { field ->
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .background(colors.surface, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (editor.text.isEmpty()) Text(label, color = colors.onSurfaceVariant, maxLines = 1)
                        field()
                    }
                },
            )
            if (friends.isNotEmpty()) {
                IconButton(onClick = ::chooseMention, enabled = !busy && !pick) {
                    if (pick && eligible == null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Outlined.AlternateEmail, contentDescription = "提及好友")
                }
            }
            TextButton(onClick = ::submit, enabled = canSend) { Text("发送") }
        }
    }
    val allowed = eligible
    if (pick && allowed != null) {
        MentionPicker(
            title = "提及好友",
            options = friends.filter { it.id in allowed }.map {
                MentionOption(
                    id = it.id, name = it.displayName, avatar = it.avatar, aliases = listOf(it.nickname),
                    identity = it.nickname.takeIf { name -> name != it.displayName },
                )
            },
            dismiss = { pick = false },
            select = { friend ->
                val updated = draft.mention(
                    roleId = friend.id,
                    name = friend.name,
                    start = editor.selection.min,
                    end = editor.selection.max,
                    maxLength = limit,
                )
                if (updated != draft) {
                    draft = updated
                    editor.showDraft(updated.text, updated.mentions.last().end + 1)
                    id = UUID.randomUUID().toString()
                }
                pick = false
            },
        )
    }
}
