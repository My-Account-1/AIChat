package local.aichat.feature.moments

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.aichat.app.AppViewModel
import local.aichat.data.AccountScope
import local.aichat.data.ApiException
import local.aichat.data.ChatDraft
import local.aichat.data.DeviceCredentialLost
import local.aichat.data.Friend
import local.aichat.data.MomentComment
import local.aichat.data.SessionChanged
import local.aichat.ui.MentionPicker
import local.aichat.ui.MentionOption
import local.aichat.ui.DraftEditor
import local.aichat.ui.draftUndo
import org.json.JSONObject

private fun IOException.isRootSessionFailure(): Boolean =
    this is SessionChanged || this is DeviceCredentialLost || (this is ApiException && status == 401)

private val DraftSaver = listSaver<DraftEditor, String>(
    save = { editor ->
        val draft = editor.current()
        val selection = editor.field.selection
        listOf(draft.text, draft.links().toString(), selection.start.toString(), selection.end.toString())
    },
    restore = {
        DraftEditor(ChatDraft.from(it[0], JSONObject(it[1])), TextRange(it[2].toInt(), it[3].toInt()))
    },
)

@Composable
internal fun MomentCommentBar(
    account: AccountScope,
    postId: String,
    replyTo: String?,
    authorId: String,
    comments: List<MomentComment>,
    confirmedCommentId: String?,
    target: String?,
    friends: List<Friend>,
    model: AppViewModel,
    busy: Boolean,
    limit: Int,
    onConfirmed: (String) -> Unit,
    onStaleConfirmation: (String) -> Unit,
    send: (String, String, Set<String>) -> Unit,
) {
    val editor = rememberSaveable(saver = DraftSaver) {
        DraftEditor(ChatDraft(), TextRange.Zero)
    }
    SideEffect { editor.maxLength = limit }
    var pick by remember { mutableStateOf(false) }
    var pickRequest by remember { mutableLongStateOf(0L) }
    var disposed by remember { mutableStateOf(false) }
    var id by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var eligible by remember { mutableStateOf<Set<String>?>(null) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    val label = target?.let { "回复 $it" } ?: "写评论"
    val canSend = !busy && editor.field.text.isNotBlank() && !pick
    var tracked by remember { mutableStateOf(editor.current()) }
    val latestAccount by rememberUpdatedState(account)
    val latestPostId by rememberUpdatedState(postId)
    val latestBusy by rememberUpdatedState(busy)
    val latestSend by rememberUpdatedState(send)
    val latestComments by rememberUpdatedState(comments)
    val latestOnConfirmed by rememberUpdatedState(onConfirmed)
    val latestOnStaleConfirmation by rememberUpdatedState(onStaleConfirmation)

    DisposableEffect(Unit) {
        onDispose {
            disposed = true
            pickRequest++
        }
    }
    DisposableEffect(account, postId) {
        onDispose {
            pick = false
            eligible = null
            pickRequest++
        }
    }

    fun committedDraft(): ChatDraft {
        val draft = editor.current()
        if (draft != tracked) {
            tracked = draft
            id = UUID.randomUUID().toString()
        }
        return draft
    }

    fun resetSubmittedDraft() {
        editor.replace(ChatDraft(), cursor = 0, reset = true)
        tracked = editor.current()
        id = UUID.randomUUID().toString()
        pick = false
        eligible = null
        pickRequest++
    }

    fun submit() {
        val draft = committedDraft()
        if (!latestBusy && !pick && draft.text.isNotBlank()) {
            latestSend(id, draft.text.trim(), draft.mentions.map { it.roleId }.toSet())
        }
    }

    fun chooseMention() {
        eligible = null
        keyboard?.hide()
        pickRequest++
        pick = true
    }

    val visibleConfirmed = remember(comments, id, authorId, replyTo) {
        comments.any { item ->
            item.id == id && item.author.id == authorId && item.replyTo == replyTo
        }
    }
    LaunchedEffect(account, postId, replyTo, confirmedCommentId, visibleConfirmed) {
        if (confirmedCommentId == null && !visibleConfirmed) return@LaunchedEffect
        committedDraft()
        val currentId = id
        val matchesVm = confirmedCommentId != null && confirmedCommentId == currentId
        val matchesProjection = latestComments.any { item ->
            item.id == currentId && item.author.id == authorId && item.replyTo == replyTo
        }
        when {
            matchesVm || matchesProjection -> {
                resetSubmittedDraft()
                latestOnConfirmed(currentId)
            }
            confirmedCommentId != null -> {
                latestOnStaleConfirmation(confirmedCommentId)
            }
        }
    }

    val canMention by rememberUpdatedState(friends.isNotEmpty())
    LaunchedEffect(editor) {
        snapshotFlow { editor.field.text.toString() }.collect {
            val mention = editor.synchronize()
            committedDraft()
            if (canMention && mention) chooseMention()
        }
    }

    LaunchedEffect(account, postId, pick, pickRequest) {
        if (!pick) {
            focus.requestFocus()
            keyboard?.show()
            return@LaunchedEffect
        }
        val request = pickRequest
        eligible = null
        fun isCurrentMentionRequest(): Boolean =
            !disposed &&
                latestAccount === account &&
                latestPostId == postId &&
                pick &&
                pickRequest == request &&
                model.isCurrentAccount(account)
        try {
            val allowed = model.momentMentionable(account, postId)
            currentCoroutineContext().ensureActive()
            if (!isCurrentMentionRequest()) return@LaunchedEffect
            eligible = allowed
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            if (!isCurrentMentionRequest()) return@LaunchedEffect
            pick = false
            if (!error.isRootSessionFailure()) {
                model.showError((error as? ApiException)?.message ?: "暂时无法读取可提及的好友")
            }
        }
    }
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 8.dp, vertical = 6.dp)) {
        if (target != null) {
            Text(label, Modifier.padding(start = 12.dp, bottom = 4.dp), maxLines = 1,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                state = editor.field,
                inputTransformation = editor.input,
                enabled = !busy,
                modifier = Modifier.weight(1f).draftUndo(editor).focusRequester(focus).semantics { contentDescription = label },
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
                        if (target == null && editor.field.text.isEmpty()) {
                            Text(label, color = colors.onSurfaceVariant, maxLines = 1)
                        }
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
            dismiss = {
                pick = false
                eligible = null
                pickRequest++
            },
            select = { friend ->
                val draft = editor.current()
                val updated = draft.mention(
                    roleId = friend.id,
                    name = friend.name,
                    start = editor.field.selection.min,
                    end = editor.field.selection.max,
                    maxLength = limit,
                )
                if (updated != draft) {
                    editor.replace(updated, updated.mentions.last().end + 1)
                    committedDraft()
                }
                pick = false
                eligible = null
                pickRequest++
            },
        )
    }
}
