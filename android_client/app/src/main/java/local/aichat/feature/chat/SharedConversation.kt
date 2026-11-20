package local.aichat.feature.chat

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import java.io.IOException
import kotlinx.coroutines.launch
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.ChatMessage
import local.aichat.data.MessageWindow
import local.aichat.data.SharedGroup
import local.aichat.data.mergeMessageRows

internal data class ChatPaging(
    val messages: List<ChatMessage>,
    val older: Boolean,
    val newer: Boolean,
    val loading: Boolean,
    val error: String?,
    val loadOlder: () -> Unit,
    val loadNewer: () -> Unit,
    val latest: () -> Unit,
    val retry: () -> Unit,
    val locate: (String) -> Unit,
    val capturePosition: (String?, Int) -> Unit,
)

private enum class Load { Initial, Older, Newer }

/** 历史窗口只拼接相邻页。窗口到达最新消息时才接入已补收的实时记录。 */
@Composable
internal fun SharedConversationPage(
    state: AppState, group: SharedGroup, model: AppViewModel, anchor: String?,
    back: () -> Unit, info: () -> Unit, search: () -> Unit, locate: (String) -> Unit,
    memberProfile: (String) -> Unit, latest: () -> Unit,
) = key(group.id, group.membershipId, group.cutoff, anchor) {
    var savedId by rememberSaveable { mutableStateOf<String?>(null) }
    var savedOffset by rememberSaveable { mutableIntStateOf(0) }
    var positionCaptured by rememberSaveable { mutableStateOf(false) }
    val restoreId = remember { if (positionCaptured) savedId else anchor }
    val restoreOffset = remember { savedOffset }
    var window by remember { mutableStateOf<MessageWindow?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(Load.Initial) }
    val scope = rememberCoroutineScope()

    suspend fun read(direction: Load) {
        if (loading) return
        loading = true
        error = null
        val current = window
        try {
            val result = model.sharedHistory(
                group = group,
                before = if (direction == Load.Older) current?.messages?.firstOrNull()?.seq else null,
                after = if (direction == Load.Newer) current?.messages?.lastOrNull()?.seq else null,
                anchor = if (direction == Load.Initial) restoreId else null,
            )
            window = when {
                current == null || direction == Load.Initial -> result
                direction == Load.Older -> current.copy(
                    messages = mergeMessageRows(result.messages, current.messages), older = result.older,
                )
                else -> result.copy(
                    messages = mergeMessageRows(current.messages, result.messages), older = current.older,
                )
            }
            loaded = true
        } catch (failure: IOException) {
            failed = direction
            error = (failure as? ApiException)?.message ?: "聊天记录加载失败"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        if (restoreId == null) window = model.cachedSharedHead(group)
        read(Load.Initial)
    }
    LaunchedEffect(state.connected) {
        if (state.connected && !loaded && error != null) read(Load.Initial)
    }

    val current = window
    val live = state.chat.messagesByConversation[group.id].orEmpty()
    val rows = remember(current, live, group.cutoff) {
        val messages = when {
            current == null -> live.filter { it.seq > group.joinedSeq }.takeLast(40)
            else -> {
                val shown = current.messages.mapTo(hashSetOf(), ChatMessage::id)
                mergeMessageRows(current.messages, live.filter {
                    it.id in shown || (!current.newer && it.seq > current.latestSeq)
                })
            }
        }
        messages.filter { group.allows(it.seq) }
    }
    ConversationPage(
        state = state,
        target = ConversationTarget.Shared(group),
        model = model,
        back = back,
        profile = info,
        search = search,
        initialMessageId = restoreId,
        initialScrollOffset = restoreOffset,
        memberProfile = memberProfile,
        paging = ChatPaging(
            messages = rows,
            older = current?.older == true,
            newer = current?.newer == true,
            loading = loading,
            error = error,
            loadOlder = { scope.launch { read(Load.Older) } },
            loadNewer = { scope.launch { read(Load.Newer) } },
            latest = latest,
            retry = { scope.launch { read(failed) } },
            locate = locate,
            capturePosition = { id, offset ->
                savedId = id
                savedOffset = offset
                positionCaptured = true
            },
        ),
    )
}
