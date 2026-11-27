package local.aichat.feature.chat

import android.database.sqlite.SQLiteException
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import java.io.IOException
import kotlinx.coroutines.launch
import local.aichat.app.ActionOrigin
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.ChatMessage
import local.aichat.data.HistoryChanged
import local.aichat.data.HistoryReadScope
import local.aichat.data.MessageWindow
import local.aichat.data.RequestDisposition
import local.aichat.data.requestDisposition

/** 等待列表恢复到指定消息和像素偏移。 */
internal data class ChatPosition(val id: String, val offset: Int)

internal data class ChatPaging(
    val messages: List<ChatMessage>,
    val older: Boolean,
    val newer: Boolean,
    val canLoadNewer: Boolean,
    val canOpenLatest: Boolean,
    val canReadToTail: Boolean,
    val markRead: (ChatMessage) -> Unit,
    val atLatestWindow: Boolean,
    val position: ChatPosition?,
    val positioned: (ChatPosition) -> Unit,
    val loading: Boolean,
    val error: String?,
    val loadOlder: () -> Unit,
    val loadNewer: () -> Unit,
    val returnToLatest: () -> Unit,
    val followSent: () -> Boolean,
    val retry: (() -> Unit)?,
    val locate: (String) -> Unit,
    val capturePosition: (String?, Int) -> Unit,
)

private enum class Load { Initial, Older, Newer }

/** 历史窗口只拼接相邻页。窗口到达最新消息时才接入已补收的实时记录。 */
@Composable
internal fun PagedConversation(
    state: AppState, target: ConversationTarget, model: AppViewModel, anchor: String?,
    origin: ActionOrigin,
    attachmentOwner: ChatAttachmentOwner,
    voiceSubmission: VoiceSubmission,
    back: () -> Unit, info: () -> Unit, search: () -> Unit, locate: (String) -> Unit,
    latest: () -> Unit, memberProfile: (String, String, Boolean) -> Unit = { _, _, _ -> },
) {
    val historyScope = state.chat.historyAccess[target.id] ?: return
    val account = state.accountScope ?: return
    val readScope = HistoryReadScope(account, state.chat.snapshotEpoch, mapOf(target.id to historyScope))
    key(readScope, target.id, anchor) {
        ConversationWindow(
            state = state,
            target = target,
            model = model,
            anchor = anchor,
            origin = origin,
            attachmentOwner = attachmentOwner,
            voiceSubmission = voiceSubmission,
            back = back,
            info = info,
            search = search,
            locate = locate,
            latest = latest,
            memberProfile = memberProfile,
            readScope = readScope,
        )
    }
}

@Composable
private fun ConversationWindow(
    state: AppState, target: ConversationTarget, model: AppViewModel, anchor: String?,
    origin: ActionOrigin,
    attachmentOwner: ChatAttachmentOwner,
    voiceSubmission: VoiceSubmission,
    back: () -> Unit, info: () -> Unit, search: () -> Unit, locate: (String) -> Unit,
    latest: () -> Unit, memberProfile: (String, String, Boolean) -> Unit,
    readScope: HistoryReadScope,
) {
    val historyScope = readScope.ranges.getValue(target.id)
    var savedId by rememberSaveable { mutableStateOf<String?>(null) }
    var savedOffset by rememberSaveable { mutableIntStateOf(0) }
    var positionCaptured by rememberSaveable { mutableStateOf(false) }
    val initialHighlight = remember { anchor.takeUnless { positionCaptured } }
    var position by remember {
        val id = if (positionCaptured) savedId else anchor
        mutableStateOf(id?.let { ChatPosition(it, savedOffset) })
    }
    var window by remember { mutableStateOf<MessageWindow?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var usingCache by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var storageFailed by remember { mutableStateOf(false) }
    var failedEpoch by remember { mutableLongStateOf(-1) }
    val connection by rememberUpdatedState(state.connection)
    var failed by remember { mutableStateOf(Load.Initial) }
    val scope = rememberCoroutineScope()
    val summary = state.chat.conversations.firstOrNull { it.id == target.id }
    var cachedOlder by remember { mutableStateOf<MessageWindow?>(null) }
    var cachedNewer by remember { mutableStateOf<MessageWindow?>(null) }
    var cachedLatest by remember { mutableStateOf<MessageWindow?>(null) }

    fun capturePosition(id: String?, offset: Int) {
        savedId = id
        savedOffset = offset
        positionCaptured = true
    }

    fun showCached(cached: MessageWindow) {
        window = cached
        loaded = true
        usingCache = true
        storageFailed = false
        failed = Load.Initial
        error = "已显示本机记录"
    }

    /** 仅用于后台探测离线可用性，存储异常静默返回空而不影响当前窗口与错误态。 */
    suspend fun probeCached(load: suspend () -> MessageWindow?): MessageWindow? =
        try {
            load()
        } catch (_: SQLiteException) {
            null
        }

    /** 按本次翻页方向选择本机窗口，连续性由历史模块判断。 */
    suspend fun cached(direction: Load, current: MessageWindow?): MessageWindow? =
        when (direction) {
            Load.Initial ->
                if (usingCache && current != null) current
                else model.cachedChatHead(readScope, target.id, position?.id ?: savedId)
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
                val page = cached(direction, current)
                storageFailed = false
                if (page != null) {
                    showCached(page)
                } else {
                    error = if (current != null) "已显示本机记录" else "聊天记录加载失败"
                }
            } catch (_: SQLiteException) {
                failed = direction
                failedEpoch = connection.httpEpoch
                storageFailed = true
                error = "本机存储读取失败"
            } finally {
                loading = false
            }
            return
        }
        error = null
        storageFailed = false
        val verifyWindow = current?.confirmed == false
        val load = if (verifyWindow) Load.Initial else direction
        val requestedPosition = position.takeIf { load == Load.Initial }
        val reviewingCache = load == Load.Initial && (usingCache || verifyWindow)
        val initial = requestedPosition?.id ?: if (reviewingCache && current != null) {
            savedId?.takeIf { id -> current.messages.any { it.id == id } } ?: current.messages.lastOrNull()?.id
        } else savedId
        val epoch = connection.httpEpoch
        var anchorMissing = false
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
                anchorMissing = true
                model.chatHistory(id = target.id, scope = readScope)
            }
            window = when {
                current == null || load == Load.Initial -> result
                else -> current.extend(result, towardNewer = load == Load.Newer)
            }
            loaded = true
            usingCache = false
            storageFailed = false
            if (anchorMissing && requestedPosition != null && position == requestedPosition &&
                result.messages.none { it.id == requestedPosition.id }
            ) {
                capturePosition(null, 0)
                position = null
            }
        } catch (_: SQLiteException) {
            failed = direction
            failedEpoch = epoch
            storageFailed = true
            error = "本机存储读取失败"
        } catch (failure: IOException) {
            failed = direction
            failedEpoch = epoch
            val keepConfirmedPage = current?.confirmed == true && load != Load.Initial
            var fallbackStorageFailed = false
            val fallback = if (!keepConfirmedPage && failure !is HistoryChanged &&
                failure.requestDisposition() == RequestDisposition.Retry
            ) {
                try {
                    cached(direction, current)
                } catch (_: SQLiteException) {
                    fallbackStorageFailed = true
                    null
                }
            } else null
            if (fallback != null) {
                showCached(fallback)
            }
            if (fallbackStorageFailed) {
                storageFailed = true
                error = "本机存储读取失败"
            } else if (anchorMissing) {
                error = failure.message ?: "聊天记录加载失败"
            } else if (fallback == null) {
                error = when {
                    failure is ApiException || failure is HistoryChanged -> failure.message
                    keepConfirmedPage -> "聊天记录翻页失败"
                    current != null -> "已显示本机记录"
                    else -> "聊天记录加载失败"
                }
            }
        } finally {
            loading = false
        }
    }

    fun retryRead() {
        scope.launch {
            val retry = when {
                !connection.httpReady && storageFailed -> failed
                position != null && window?.confirmed != true -> Load.Initial
                else -> failed
            }
            read(retry)
        }
    }

    LaunchedEffect(Unit) {
        var preReadStorageFailed = false
        val cached = try {
            model.cachedChatHead(readScope, target.id, position?.id)
        } catch (_: SQLiteException) {
            preReadStorageFailed = true
            null
        }
        if (cached != null) window = cached
        if (connection.httpReady) {
            read(Load.Initial)
        } else if (preReadStorageFailed) {
            failed = Load.Initial
            failedEpoch = connection.httpEpoch
            storageFailed = true
            error = "本机存储读取失败"
        } else {
            if (cached != null) showCached(cached)
            else error = "聊天记录加载失败"
        }
    }
    LaunchedEffect(connection.httpReady, connection.httpEpoch, loading, error) {
        if (connection.httpReady && !loading && error != null && connection.httpEpoch > failedEpoch) {
            retryRead()
        }
    }

    val current = window
    LaunchedEffect(state.connected, usingCache, current?.messages?.firstOrNull()?.seq, current?.messages?.lastOrNull()?.seq) {
        if (!state.connected || usingCache) {
            cachedOlder = probeCached { cached(Load.Older, current) }
            cachedNewer = probeCached { cached(Load.Newer, current) }
            cachedLatest = probeCached { model.cachedChatHead(readScope, target.id, anchor = null) }
        }
    }
    val live = state.chat.messagesByConversation[target.id].orEmpty().filter { historyScope.allows(it.seq) }
    val knownTail = maxOf(current?.latestSeq ?: 0, summary?.lastSeq ?: 0, live.lastOrNull()?.seq ?: 0)
    val loadedTail = current?.messages?.lastOrNull()?.seq ?: 0
    val newer = current?.newer == true || knownTail > loadedTail
    LaunchedEffect(state.connected, loaded, loadedTail, knownTail, current?.newer, loading, position) {
        if (position == null && state.connected && loaded && current?.newer == false &&
            knownTail > loadedTail && !loading && error == null
        ) {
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
    fun openLatest() {
        if (connection.httpReady || position != null) latest()
        else cachedLatest?.let(::showCached)
    }
    ConversationPage(
        state = state,
        target = target,
        model = model,
        origin = origin,
        attachmentOwner = attachmentOwner,
        voiceSubmission = voiceSubmission,
        back = back,
        profile = info,
        search = search,
        highlightedMessageId = initialHighlight,
        memberProfile = memberProfile,
        paging = ChatPaging(
            messages = rows,
            older = if (state.connected && !usingCache) current?.older == true else cachedOlder != null,
            newer = current != null && newer,
            canLoadNewer = state.connected || cachedNewer != null,
            canOpenLatest = position != null || state.connected ||
                cachedLatest?.messages?.lastOrNull()?.seq?.let { it > loadedTail } == true,
            canReadToTail = canReadToTail,
            markRead = { message -> model.markRead(readScope, target.id, message) },
            atLatestWindow = !newer,
            position = position,
            positioned = { shown ->
                if (position == shown) {
                    capturePosition(shown.id, shown.offset)
                    position = null
                }
            },
            loading = loading,
            error = error,
            loadOlder = { scope.launch { read(Load.Older) } },
            loadNewer = { scope.launch { read(Load.Newer) } },
            returnToLatest = ::openLatest,
            followSent = {
                if (position != null) false
                else {
                    if (current != null && newer) openLatest()
                    true
                }
            },
            retry = if (connection.httpReady || storageFailed) ::retryRead else null,
            locate = locate,
            capturePosition = ::capturePosition,
        ),
    )
}
