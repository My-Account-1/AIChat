package local.aichat.feature

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.text.BreakIterator
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ChatData
import local.aichat.data.ChatMessage
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.HistoryReadScope
import local.aichat.data.HumanContact
import local.aichat.data.MessageSearch
import local.aichat.data.matchesText
import local.aichat.data.searchFold
import local.aichat.ui.Avatar
import local.aichat.ui.GroupAvatar
import local.aichat.ui.SettingRow
import local.aichat.ui.SharedGroupAvatar
import local.aichat.ui.messageTime

/** 搜索和定位共用当前账号的会话投影。 */
private class SearchIndex(private val chat: ChatData) {
    val historyScopes = chat.historyAccess
    val friends = chat.friends.filter { it.conversationId in historyScopes }
    val friendsById = friends.associateBy(Friend::id)
    val privateChats = friends.associateBy(Friend::conversationId)
    val humanChats = chat.contacts.filter { it.conversationId in historyScopes }.associateBy(HumanContact::conversationId)
    val groups = chat.groups.filter { it.id in historyScopes }.associateBy(GroupInfo::id)
    val sharedGroups = chat.sharedGroups.associateBy { it.id }

    fun title(id: String) = groups[id]?.title ?: sharedGroups[id]?.title ?: privateChats[id]?.displayName ?: humanChats[id]?.displayName
    fun allowed(message: ChatMessage) =
        historyScopes[message.conversationId]?.allows(message.seq) == true

    fun sender(message: ChatMessage): String {
        val member = sharedGroups[message.conversationId]?.members?.firstOrNull { it.id == message.senderId }
        return chat.displayName(message.senderId, member?.displayName ?: message.senderName)
    }
}

/** 搜索以折叠后的文本匹配，摘录与标色仍使用原字形。 */
private fun excerpt(source: String, term: String): Triple<String, String, String>? {
    if (term.isEmpty()) return null
    val iterator = BreakIterator.getCharacterInstance().apply { setText(source) }
    val folded = StringBuilder()
    val offsets = mutableListOf<Pair<Int, Int>>()
    var from = iterator.first()
    var until = iterator.next()
    while (until != BreakIterator.DONE) {
        val part = source.substring(from, until).searchFold()
        folded.append(part)
        repeat(part.length) { offsets.add(from to until) }
        from = until
        until = iterator.next()
    }
    val start = folded.indexOf(term)
    if (start < 0) return null
    val first = offsets[start].first
    val last = offsets[start + term.length - 1].second
    val shortenFrom = if (first > 20) iterator.preceding(first - 19) else 0
    val shortenUntil = if (source.length - last > 52) iterator.following(last + 48) else source.length
    val prefix = (if (shortenFrom > 0) "…" else "") + source.substring(shortenFrom, first)
    val suffix = source.substring(last, shortenUntil) + if (shortenUntil < source.length) "…" else ""
    return Triple(prefix, source.substring(first, last), suffix)
}

/** 会话权限或快照变化时，原查询的分页失效。 */
internal data class ChatSearchQuery(
    val text: String,
    val scope: HistoryReadScope,
)

/** 缓存和服务端维护各自的分页进度，返回搜索页继续使用同一次查询。 */
internal class ChatSearchState {
    private var query: ChatSearchQuery? = null
    private var results = ChatSearchResults()

    fun resultsFor(request: ChatSearchQuery): ChatSearchResults {
        if (query != request) {
            query = request
            results = ChatSearchResults()
        }
        return results
    }
}

internal class ChatSearchResults {
    val remote = SearchResultPages()
    val cached = SearchResultPages()
    var remoteEpoch by mutableLongStateOf(-1L)
}

private data class RemoteRefreshTarget(
    val query: ChatSearchQuery,
    val enabled: Boolean,
    val connected: Boolean,
    val epoch: Long,
)

internal enum class SearchFailure { Network, Storage }

internal class SearchResultPages {
    var rows by mutableStateOf(emptyList<ChatMessage>())
        private set
    var nextBefore by mutableStateOf<Long?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var failure by mutableStateOf<SearchFailure?>(null)
        private set
    val failed: Boolean
        get() = failure != null
    var failedBefore by mutableStateOf<Long?>(null)
        private set
    private var paged = false
    private val gate = Mutex()

    /** 首屏刷新与已翻页结果重叠时保留后面的页。 */
    suspend fun load(
        before: Long?,
        waitForIdle: Boolean = false,
        canStart: () -> Boolean = { true },
        canCommit: () -> Boolean = { true },
        fetch: suspend (Long?) -> MessageSearch,
    ): Boolean {
        if (waitForIdle) {
            gate.lock()
        } else if (!gate.tryLock()) {
            return false
        }
        try {
            currentCoroutineContext().ensureActive()
            if (!canStart()) return false
            loading = true
            failure = null
            val page = fetch(before)
            currentCoroutineContext().ensureActive()
            if (!canCommit()) return false
            val oldHead = rows.firstOrNull()
            val newTail = page.messages.lastOrNull()
            val hasOverlap = before == null && paged && page.nextBefore != null &&
                oldHead != null && newTail != null && newTail.seq <= oldHead.seq
            rows = when {
                hasOverlap -> (page.messages + rows).distinctBy(ChatMessage::id)
                before != null -> (rows + page.messages).distinctBy(ChatMessage::id)
                else -> page.messages
            }
            if (!hasOverlap) nextBefore = page.nextBefore
            paged = before != null || hasOverlap
            loaded = true
            return true
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            if (!canCommit()) return false
            failedBefore = before
            failure = SearchFailure.Network
            return false
        } catch (_: SQLiteException) {
            currentCoroutineContext().ensureActive()
            if (!canCommit()) return false
            failedBefore = before
            failure = SearchFailure.Storage
            return false
        } finally {
            loading = false
            gate.unlock()
        }
    }
}

@Composable
internal fun SearchPage(
    state: AppState,
    model: AppViewModel,
    contactsOnly: Boolean,
    conversationId: String?,
    searchState: ChatSearchState,
    back: () -> Unit,
    openFriend: (String) -> Unit,
    openHuman: (String) -> Unit,
    openChat: (id: String, anchor: String?) -> Unit,
) {
    val account = state.accountScope ?: return
    var query by rememberSaveable { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val index = remember(state.chat.friends, state.chat.groups, state.chat.sharedGroups, state.chat.contacts) {
        SearchIndex(state.chat)
    }
    val scope = index.title(conversationId.orEmpty())
    val label = when {
        contactsOnly -> "搜索联系人"
        scope != null -> "搜索聊天记录"
        else -> "搜索联系人、群聊、聊天记录"
    }
    val term = query.trim()
    val folded = remember(term) { term.searchFold() }
    val remoteSearch = !contactsOnly && term.isNotEmpty()
    val membership = if (conversationId == null) index.historyScopes
        else index.historyScopes.filterKeys { it == conversationId }
    val readScope = HistoryReadScope(account, state.chat.snapshotEpoch, membership)
    val searchKey = ChatSearchQuery(term, readScope)
    val result = remember(searchKey, searchState) { searchState.resultsFor(searchKey) }
    val remote = result.remote
    val cached = result.cached
    val epoch = state.connection.httpEpoch
    val cachedReady = !remoteSearch || cached.loaded || cached.failed
    val remoteReady = !remoteSearch || !state.connected || remote.failed ||
        (remote.loaded && result.remoteEpoch == epoch)
    val jobs = key(searchKey) { rememberCoroutineScope() }
    val list = key(searchKey) { rememberLazyListState() }
    val refreshTarget = RemoteRefreshTarget(
        query = searchKey,
        enabled = remoteSearch,
        connected = state.connected,
        epoch = epoch,
    )
    val latestRefreshTarget by rememberUpdatedState(refreshTarget)
    val latestSearchKey by rememberUpdatedState(searchKey)
    fun isCurrentSearch(): Boolean =
        model.isCurrentAccount(account) && latestSearchKey == searchKey && query.trim() == term
    suspend fun fetch(position: Long?) {
        val loaded = remote.load(
            before = position,
            canStart = ::isCurrentSearch,
            canCommit = ::isCurrentSearch,
            fetch = { model.searchMessages(readScope, conversationId, term, it) },
        )
        if (position == null && loaded && isCurrentSearch()) result.remoteEpoch = epoch
    }
    suspend fun refreshHead(target: RemoteRefreshTarget) {
        val valid = {
            model.isCurrentAccount(target.query.scope.account) &&
                latestRefreshTarget == target &&
                query.trim() == target.query.text &&
                result.remoteEpoch != target.epoch
        }
        val loaded = remote.load(
            before = null,
            waitForIdle = true,
            canStart = valid,
            canCommit = valid,
            fetch = { model.searchMessages(readScope, conversationId, term, it) },
        )
        if (loaded && model.isCurrentAccount(target.query.scope.account) &&
            latestRefreshTarget == target && query.trim() == target.query.text
        ) {
            result.remoteEpoch = target.epoch
        }
    }
    LaunchedEffect(searchKey, remoteSearch, state.connected, epoch) {
        if (remoteSearch && state.connected && result.remoteEpoch != epoch) {
            delay(250)
            refreshHead(refreshTarget)
        }
    }
    val friends = remember(index, term, conversationId) {
        if (term.isEmpty() || conversationId != null) emptyList()
        else index.friends.filter { it.matchesName(term) }.sortedBy(Friend::displayName)
    }
    val groups = remember(index, term, conversationId, contactsOnly) {
        if (term.isEmpty() || contactsOnly || conversationId != null) emptyList()
        else index.groups.values.filter { folded in it.title.searchFold() }.sortedBy(GroupInfo::title)
    }
    val sharedGroups = remember(index, term, conversationId, contactsOnly) {
        if (term.isEmpty() || contactsOnly || conversationId != null) emptyList()
        else index.sharedGroups.values.filter { folded in it.title.searchFold() }.sortedBy { it.title }
    }
    val people = remember(index, term, conversationId, contactsOnly) {
        if (term.isEmpty() || conversationId != null) emptyList()
        else index.humanChats.values.filter { (it.active || !contactsOnly) && it.matchesName(term) }.sortedBy(HumanContact::displayName)
    }
    suspend fun fetchCached(position: Long?) {
        cached.load(
            before = position,
            canStart = ::isCurrentSearch,
            canCommit = ::isCurrentSearch,
            fetch = { model.cachedSearchMessages(readScope, conversationId, term, it) },
        )
    }
    LaunchedEffect(searchKey, remoteSearch) {
        if (remoteSearch && !cached.loaded) {
            delay(250)
            fetchCached(null)
        }
    }
    val visibleMatches = remember(cached.rows, remote.rows, index, term, state.connected) {
        if (term.isEmpty()) emptyList()
        else (cached.rows + remote.rows.takeIf { state.connected }.orEmpty()).filter(index::allowed)
            .filter { it.matchesText(folded) }
            .associateBy(ChatMessage::id).values.sortedByDescending(ChatMessage::seq)
    }
    LaunchedEffect(Unit) {
        if (query.isEmpty()) focus.requestFocus()
    }
    Row(
        modifier = Modifier.fillMaxWidth().background(colors.background)
            .padding(end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = back) {
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = "返回")
        }
        BasicTextField(
            value = query,
            onValueChange = { query = it.take(200) },
            modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = label },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            decorationBox = { field ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .background(colors.surface, RoundedCornerShape(8.dp)).padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Search, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                    Box(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        if (query.isEmpty()) Text(label, color = colors.onSurfaceVariant, maxLines = 1)
                        field()
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = ""; focus.requestFocus(); keyboard?.show() }) {
                            Icon(Icons.Outlined.Close, contentDescription = "清空搜索")
                        }
                    }
                }
            },
        )
    }
    LazyColumn(Modifier.fillMaxSize().background(colors.surface).imePadding(), state = list) {
        if (friends.isNotEmpty() || people.isNotEmpty()) item { SearchHeading("联系人") }
        items(people, key = { "human:" + it.id }) { person ->
            SearchResult(
                title = person.displayName,
                detail = person.peer.username,
                avatar = { Avatar(size = 40, imageData = person.peer.avatar) },
                open = {
                    keyboard?.hide()
                    if (contactsOnly) openHuman(person.id) else openChat(checkNotNull(person.conversationId), null)
                },
            )
        }
        items(friends, key = { "friend:" + it.id }) { friend ->
            SearchResult(
                title = friend.displayName,
                detail = friend.nickname.takeIf { it != friend.displayName },
                avatar = { Avatar(size = 40, imageData = friend.avatar) },
                open = {
                    keyboard?.hide()
                    if (contactsOnly) openFriend(friend.id) else openChat(friend.conversationId, null)
                },
            )
        }
        if (groups.isNotEmpty() || sharedGroups.isNotEmpty()) item { SearchHeading("群聊") }
        items(sharedGroups, key = { "shared:" + it.id }) { group ->
            SearchResult(
                title = group.title,
                avatar = { SharedGroupAvatar(group, model, state.connected, size = 40) },
                open = { keyboard?.hide(); openChat(group.id, null) },
            )
        }
        items(groups, key = { "group:" + it.id }) { group ->
            SearchResult(
                title = group.title,
                avatar = { GroupAvatar(group.avatars(state.profile, index.friendsById), size = 40) },
                open = { keyboard?.hide(); openChat(group.id, null) },
            )
        }
        if (!cachedReady || !remoteReady || cached.loading || remote.loading) {
            item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }
        if (visibleMatches.isNotEmpty()) item { SearchHeading(scope ?: "聊天记录") }
        items(visibleMatches, key = { "message:" + it.id }) { message ->
            val title = index.title(message.conversationId) ?: return@items
            val asset = message.links.asset
            val detail = if (asset?.name?.searchFold()?.contains(folded) == true) {
                asset.name
            } else {
                message.text.ifBlank { asset?.name.orEmpty() }
            }
            SearchResult(
                title = if (conversationId == null) title
                    else index.sender(message),
                detail = detail,
                match = folded,
                time = messageTime(message.createdAt),
                open = { keyboard?.hide(); openChat(message.conversationId, message.id) },
            )
        }
        if (remoteSearch && !remote.loading && !state.connected) item {
            SearchHeading(if (state.connection.httpEpoch == 0L) "显示本机记录" else "离线 · 显示本机记录")
        } else if (remoteSearch && !remote.loading && remote.failed) item {
            val remoteFailureLabel =
                if (remote.failure == SearchFailure.Storage) "本机存储读取失败"
                else "服务器结果加载失败"
            SettingRow(remoteFailureLabel, value = "重试", click = { jobs.launch { fetch(remote.failedBefore) } })
        } else if (remoteSearch && !remote.loading && remote.nextBefore != null) item {
            SettingRow("更早结果", click = { jobs.launch { fetch(remote.nextBefore) } })
        }
        if (remoteSearch && (!state.connected || remote.failed) && !cached.loading) {
            if (cached.failed) item {
                val cachedFailureLabel =
                    if (cached.failure == SearchFailure.Storage) "本机记录读取失败"
                    else "本机记录加载失败"
                SettingRow(
                    title = cachedFailureLabel,
                    value = "重试",
                    click = { jobs.launch { fetchCached(cached.failedBefore) } },
                )
            } else if (cached.nextBefore != null) item {
                SettingRow(
                    title = "更早缓存",
                    click = { jobs.launch { fetchCached(cached.nextBefore) } },
                )
            }
        }
        if (term.isNotEmpty() && friends.isEmpty() && people.isEmpty() && groups.isEmpty() &&
            sharedGroups.isEmpty() && visibleMatches.isEmpty() && cachedReady && remoteReady &&
            remote.nextBefore == null && !cached.loading && !remote.loading && !remote.failed &&
            (contactsOnly || state.connected)
        ) {
            item { SearchHeading("没有找到相关结果") }
        }
    }
}

@Composable
private fun SearchHeading(title: String) {
    Text(
        title,
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun SearchResult(
    title: String,
    detail: String? = null,
    match: String = "",
    time: String? = null,
    avatar: (@Composable () -> Unit)? = null,
    open: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = 60.dp)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        avatar?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrBlank()) {
                val colors = MaterialTheme.colorScheme
                val parts = remember(detail, match) { excerpt(detail, match) }
                Text(
                    text = buildAnnotatedString {
                        if (parts == null) append(detail)
                        else {
                            append(parts.first)
                            withStyle(SpanStyle(color = colors.primary)) { append(parts.second) }
                            append(parts.third)
                        }
                    },
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (time != null) Text(time, style = MaterialTheme.typography.labelSmall)
    }
    HorizontalDivider(Modifier.padding(start = if (avatar == null) 18.dp else 70.dp), thickness = 0.5.dp)
}
