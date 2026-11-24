package local.aichat.feature.chat

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import java.io.IOException
import kotlinx.coroutines.launch
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.ChatMessage
import local.aichat.data.HistoryChanged
import local.aichat.data.HistoryReadScope
import local.aichat.data.MessageWindow
import local.aichat.data.RequestDisposition
import local.aichat.data.requestDisposition

internal data class ChatPaging(
    val messages: List<ChatMessage>,
    val older: Boolean,
    val newer: Boolean,
    val canLoadNewer: Boolean,
    val canOpenLatest: Boolean,
    val canReadToTail: Boolean,
    val markRead: (ChatMessage) -> Unit,
    val atLatestWindow: Boolean,
    val anchorSettled: Boolean,
    val loading: Boolean,
    val error: String?,
    val loadOlder: () -> Unit,
    val loadNewer: () -> Unit,
    val latest: () -> Unit,
    val retry: (() -> Unit)?,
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
    val historyScope = state.chat.historyAccess[target.id] ?: return
    val account = state.accountScope ?: return
    val readScope = HistoryReadScope(account, state.chat.snapshotEpoch, mapOf(target.id to historyScope))
    key(readScope, target.id, anchor) {
        ConversationWindow(
            state, target, model, anchor, back, info, search, locate, latest, memberProfile, readScope,
        )
    }
}

@Composable
private fun ConversationWindow(
    state: AppState, target: ConversationTarget, model: AppViewModel, anchor: String?,
    back: () -> Unit, info: () -> Unit, search: () -> Unit, locate: (String) -> Unit,
    latest: () -> Unit, memberProfile: (String, String, Boolean) -> Unit,
    readScope: HistoryReadScope,
) {
    val historyScope = readScope.ranges.getValue(target.id)
    var savedId by rememberSaveable { mutableStateOf<String?>(null) }
    var savedOffset by rememberSaveable { mutableIntStateOf(0) }
    var positionCaptured by rememberSaveable { mutableStateOf(false) }
    val restoreId = remember { if (positionCaptured) savedId else anchor }
    val restoreOffset = remember { savedOffset }
    var window by remember { mutableStateOf<MessageWindow?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var usingCache by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var failedEpoch by remember { mutableLongStateOf(-1) }
    val connection by rememberUpdatedState(state.connection)
    var failed by remember { mutableStateOf(Load.Initial) }
    val scope = rememberCoroutineScope()
    val summary = state.chat.conversations.firstOrNull { it.id == target.id }
    var cachedOlder by remember { mutableStateOf<MessageWindow?>(null) }
    var cachedNewer by remember { mutableStateOf<MessageWindow?>(null) }
    var cachedLatest by remember { mutableStateOf<MessageWindow?>(null) }

    fun showCached(cached: MessageWindow) {
        window = cached
        loaded = true
        usingCache = true
        failed = Load.Initial
        error = "已显示本机记录"
    }

    /** 按本次翻页方向选择本机窗口，连续性由历史模块判断。 */
    suspend fun cached(direction: Load, current: MessageWindow?): MessageWindow? =
        when (direction) {
            Load.Initial ->
                if (usingCache && current != null) current
                else model.cachedChatHead(readScope, target.id, restoreId)?.takeIf { page ->
                    restoreId == null || page.messages.any { it.id == restoreId }
                }
            Load.Older -> current?.messages?.firstOrNull()?.seq?.let {
                model.cachedChatNeighbor(readScope, target.id, it, newer = false)
            }
            Load.Newer -> current?.messages?.lastOrNull()?.seq?.let {
                model.cachedChatNeighbor(readScope, target.id, it, newer = true)
            }
        }

    suspend fun read(direction: Load) {
        if (loading) return
        val current = window
        loading = true
        if (!connection.httpReady) {
            try {
                cached(direction, current)?.let(::showCached)
            } finally {
                loading = false
            }
            return
        }
        error = null
        val verifyWindow = current?.confirmed == false
        val load = if (verifyWindow) Load.Initial else direction
        val reviewingCache = load == Load.Initial && (usingCache || verifyWindow)
        val initial = if (reviewingCache && current != null && (loaded || restoreId == null)) {
            savedId?.takeIf { id -> current.messages.any { it.id == id } } ?: current.messages.lastOrNull()?.id
        } else restoreId
        val epoch = connection.httpEpoch
        try {
            val result = try {
                model.chatHistory(
                    id = target.id, scope = readScope,
                    before = if (load == Load.Older) current?.messages?.firstOrNull()?.seq else null,
                    after = if (load == Load.Newer) current?.messages?.lastOrNull()?.seq ?: 0 else null,
                    anchor = if (load == Load.Initial) initial else null,
                )
            } catch (failure: ApiException) {
                if (load != Load.Initial || initial == null || failure.status != 404) throw failure
                model.chatHistory(id = target.id, scope = readScope)
            }
            window = when {
                current == null || load == Load.Initial -> result
                else -> current.extend(result, towardNewer = load == Load.Newer)
            }
            loaded = true
            usingCache = false
        } catch (failure: IOException) {
            failed = direction
            failedEpoch = epoch
            val fallback = if (failure !is HistoryChanged && failure.requestDisposition() == RequestDisposition.Retry) {
                cached(direction, current)
            } else null
            if (fallback != null) {
                showCached(fallback)
            } else {
                error = when {
                    failure is ApiException || failure is HistoryChanged -> failure.message
                    current != null -> "已显示本机记录"
                    else -> "聊天记录加载失败"
                }
            }
        } finally {
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        val cached = model.cachedChatHead(readScope, target.id, restoreId)
        window = cached
        if (connection.httpReady) {
            read(Load.Initial)
        } else {
            if (cached != null && (restoreId == null || cached.messages.any { it.id == restoreId })) showCached(cached)
            else error = if (cached != null) "已显示本机记录" else "聊天记录加载失败"
        }
    }
    LaunchedEffect(connection.httpReady, connection.httpEpoch, loading, error) {
        if (connection.httpReady && !loading && error != null && connection.httpEpoch > failedEpoch) {
            scope.launch { read(failed) }
        }
    }

    val current = window
    LaunchedEffect(state.connected, usingCache, current?.messages?.firstOrNull()?.seq, current?.messages?.lastOrNull()?.seq) {
        if (!state.connected || usingCache) {
            cachedOlder = cached(Load.Older, current)
            cachedNewer = cached(Load.Newer, current)
            cachedLatest = model.cachedChatHead(readScope, target.id, anchor = null)
        }
    }
    val live = state.chat.messagesByConversation[target.id].orEmpty().filter { historyScope.allows(it.seq) }
    val knownTail = maxOf(current?.latestSeq ?: 0, summary?.lastSeq ?: 0, live.lastOrNull()?.seq ?: 0)
    val loadedTail = current?.messages?.lastOrNull()?.seq ?: 0
    val newer = current?.newer == true || knownTail > loadedTail
    LaunchedEffect(state.connected, loaded, loadedTail, knownTail, current?.newer, loading) {
        if (state.connected && loaded && current?.newer == false && knownTail > loadedTail && !loading && error == null) {
            scope.launch { read(Load.Newer) }
        }
    }
    val rows = remember(current, live, historyScope) {
        current?.withCurrentRows(live, historyScope).orEmpty()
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
            older = if (state.connected && !usingCache) current?.older == true else cachedOlder != null,
            newer = current != null && newer,
            canLoadNewer = state.connected || cachedNewer != null,
            canOpenLatest = state.connected || cachedLatest?.messages?.lastOrNull()?.seq?.let { it > loadedTail } == true,
            canReadToTail = canReadToTail,
            markRead = { message -> model.markRead(readScope, target.id, message) },
            atLatestWindow = !newer,
            anchorSettled = loaded || (!connection.httpReady && !loading && error != null),
            loading = loading,
            error = error,
            loadOlder = { scope.launch { read(Load.Older) } },
            loadNewer = { scope.launch { read(Load.Newer) } },
            latest = {
                if (connection.httpReady) latest()
                else cachedLatest?.let(::showCached)
            },
            retry = if (connection.httpReady) ({ scope.launch { read(failed) }; Unit }) else null,
            locate = locate,
            capturePosition = { id, offset ->
                savedId = id
                savedOffset = offset
                positionCaptured = true
            },
        ),
    )
}
