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
import local.aichat.data.mergeMessageRows

internal data class ChatPaging(
    val messages: List<ChatMessage>,
    val older: Boolean,
    val newer: Boolean,
    val canReadToTail: Boolean,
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
internal fun PagedConversation(
    state: AppState, target: ConversationTarget, model: AppViewModel, anchor: String?,
    back: () -> Unit, info: () -> Unit, search: () -> Unit, locate: (String) -> Unit,
    latest: () -> Unit, memberProfile: (String, String, Boolean) -> Unit = { _, _, _ -> },
) {
    val group = (target as? ConversationTarget.Shared)?.group
    val human = (target as? ConversationTarget.Human)?.contact
    val historyScope = group?.let { "${it.membershipId}:${it.cutoff}" }
        ?: human?.let { "${it.friendshipId}:${target.state}" }
        ?: target.state
    key(state.identityKey, target.id, historyScope, anchor) {
        ConversationWindow(state, target, model, anchor, back, info, search, locate, latest, memberProfile, historyScope)
    }
}

@Composable
private fun ConversationWindow(
    state: AppState, target: ConversationTarget, model: AppViewModel, anchor: String?,
    back: () -> Unit, info: () -> Unit, search: () -> Unit, locate: (String) -> Unit,
    latest: () -> Unit, memberProfile: (String, String, Boolean) -> Unit, historyScope: String,
) {
    val group = (target as? ConversationTarget.Shared)?.group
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
    val summary = state.chat.conversations.firstOrNull { it.id == target.id }

    suspend fun read(direction: Load) {
        if (loading) return
        loading = true
        error = null
        val current = window
        try {
            val result = model.chatHistory(
                id = target.id, scope = historyScope,
                before = if (direction == Load.Older) current?.messages?.firstOrNull()?.seq else null,
                after = if (direction == Load.Newer) current?.messages?.lastOrNull()?.seq ?: 0 else null,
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
            error = when {
                failure is ApiException -> failure.message
                current != null -> "已显示本机记录"
                else -> "聊天记录加载失败"
            }
        } finally {
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        window = model.cachedChatHead(target.id, historyScope, restoreId, group?.cutoff)
        read(Load.Initial)
    }
    LaunchedEffect(state.connected) {
        if (state.connected && !loaded && error != null) read(Load.Initial)
    }

    val current = window
    val live = state.chat.messagesByConversation[target.id].orEmpty().filter { group?.allows(it.seq) != false }
    val knownTail = maxOf(current?.latestSeq ?: 0, summary?.lastSeq ?: 0, live.lastOrNull()?.seq ?: 0)
    val loadedTail = current?.messages?.lastOrNull()?.seq ?: 0
    val newer = current?.newer == true || knownTail > loadedTail
    LaunchedEffect(state.connected, loaded, loadedTail, knownTail, current?.newer, loading) {
        if (state.connected && loaded && current?.newer == false && knownTail > loadedTail && !loading && error == null) {
            scope.launch { read(Load.Newer) }
        }
    }
    val rows = remember(current, live, group?.cutoff) {
        val changed = live.associateBy(ChatMessage::id)
        current?.messages.orEmpty().filter { group?.allows(it.seq) != false }.map { changed[it.id] ?: it }
    }
    val readSeq = summary?.readSeq ?: 0
    val canReadToTail = current?.confirmed == true && !newer && (
        !current.older || (rows.firstOrNull()?.seq ?: Long.MAX_VALUE) <= readSeq
    )
    ConversationPage(
        state = state,
        target = target,
        model = model,
        back = back,
        profile = info,
        search = search,
        initialMessageId = restoreId,
        initialScrollOffset = restoreOffset,
        highlightedMessageId = anchor,
        memberProfile = memberProfile,
        paging = ChatPaging(
            messages = rows,
            older = state.connected && current?.older == true,
            newer = current != null && newer,
            canReadToTail = canReadToTail,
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
