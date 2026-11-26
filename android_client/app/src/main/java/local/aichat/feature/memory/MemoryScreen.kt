package local.aichat.feature.memory

import android.database.sqlite.SQLiteException
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.Friend
import local.aichat.data.MemoryReadScope
import local.aichat.data.MemoryRecord
import local.aichat.data.MemorySource
import local.aichat.data.normalizeMemoryQuery
import local.aichat.ui.Header
import local.aichat.ui.OptionSegments
import local.aichat.ui.SettingRow
import local.aichat.ui.SwitchRow
import local.aichat.ui.messageTime

private const val MEMORY_STORAGE_READ_ERROR = "本机存储读取失败"
private const val MEMORY_ACCESS_REFRESH_ERROR = "权限已保存，本机刷新失败"

internal data class MemoryQuery(
    val scope: MemoryReadScope,
    val source: String?,
    val term: String,
    val keyword: Boolean,
    val start: Long?,
    val end: Long?,
    val refresh: Int,
)

internal data class MemoryResults(
    val records: List<MemoryRecord> = emptyList(),
    val nextBefore: Long? = null,
    val semanticStatus: String? = null,
    val queryError: String? = null,
    val keywordFallback: Boolean = false,
    val loading: Boolean = true,
    val loaded: Boolean = false,
    val error: String? = null,
)

/** 追踪单条异步槽位的当前请求代次，阻止已取消的旧请求回写共享状态。 */
internal class RequestOwnership {
    private var current = 0L

    fun next(): Long = ++current

    fun isCurrent(ticket: Long): Boolean = current == ticket
}

internal class MemorySearchSlot(
    val results: MutableState<MemoryResults> = mutableStateOf(MemoryResults()),
    val ownership: RequestOwnership = RequestOwnership(),
)

/** 结果随导航条目保留，查询条件改变时重新加载。 */
internal class MemorySearchState {
    private var query: MemoryQuery? = null
    private var slot = MemorySearchSlot()

    internal fun slotFor(request: MemoryQuery): MemorySearchSlot {
        if (query != request) {
            query = request
            slot = MemorySearchSlot()
        }
        return slot
    }

    fun resultsFor(request: MemoryQuery): MutableState<MemoryResults> = slotFor(request).results
}

/** 按来源和时间浏览角色记忆，选择记录后展开同一来源的上下文。 */
@Composable
internal fun MemoryScreen(
    friend: Friend,
    readScope: MemoryReadScope,
    anchorId: String?,
    conversationId: String?,
    model: AppViewModel,
    searchState: MemorySearchState,
    connected: Boolean,
    canOpenChat: Boolean,
    back: () -> Unit,
    select: (String?) -> Unit,
    selectSource: (String?) -> Unit,
    openChat: () -> Unit,
) {
    var text by rememberSaveable(friend.id, conversationId) { mutableStateOf("") }
    var query by rememberSaveable(friend.id, conversationId) { mutableStateOf("") }
    var keyword by rememberSaveable(friend.id, conversationId) { mutableStateOf(true) }
    var start by rememberSaveable(friend.id) { mutableStateOf<Long?>(null) }
    var end by rememberSaveable(friend.id) { mutableStateOf<Long?>(null) }
    var picker by rememberSaveable { mutableStateOf("") }
    var refresh by rememberSaveable { mutableIntStateOf(0) }
    var sourceRefresh by remember { mutableIntStateOf(0) }
    val request = MemoryQuery(readScope, conversationId, query, keyword, start, end, refresh)
    val searchSlot = remember(request, searchState) { searchState.slotFor(request) }
    var result by searchSlot.results
    val sourceOwnership = remember { RequestOwnership() }
    var sources by remember(readScope) { mutableStateOf(emptyList<MemorySource>()) }
    var sourceLoading by remember(readScope) { mutableStateOf(connected) }
    var sourceFailed by remember(readScope) { mutableStateOf(!connected) }
    val latestConnected by rememberUpdatedState(connected)
    val latestReadScope by rememberUpdatedState(readScope)
    val currentSourceId = conversationId ?: friend.conversationId
    val latestSourceId by rememberUpdatedState(currentSourceId)
    val scope = key(request, connected) {
        rememberCoroutineScope()
    }
    val saves = rememberCoroutineScope()
    var savingSource by remember(readScope) { mutableStateOf<String?>(null) }
    var accessError by remember(readScope, conversationId) { mutableStateOf<String?>(null) }
    val scroll = key(request) { rememberLazyListState() }
    val focus = LocalFocusManager.current

    suspend fun load(before: Long?) {
        val slot = searchSlot
        if (before != null && slot.results.value.loading) return
        val ticket = slot.ownership.next()
        slot.results.value = slot.results.value.copy(loading = true, error = null)
        try {
            val page =
                model.memoryPage(
                    scope = request.scope,
                    query = request.term,
                    keyword = request.keyword || (before != null && slot.results.value.keywordFallback),
                    before = before,
                    conversationId = request.source,
                    start = dateBoundary(request.start),
                    end = dateBoundary(request.end, nextDay = true),
                )
            currentCoroutineContext().ensureActive()
            if (slot.ownership.isCurrent(ticket)) {
                val current = slot.results.value
                slot.results.value = MemoryResults(
                    records = if (before == null) page.records
                    else (current.records + page.records).distinctBy(MemoryRecord::id),
                    nextBefore = page.nextBefore,
                    semanticStatus = page.semanticStatus,
                    queryError = if (before == null) page.queryError else current.queryError,
                    keywordFallback = page.keywordFallback || (before != null && current.keywordFallback),
                    loaded = true,
                    loading = false,
                )
            }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            if (slot.ownership.isCurrent(ticket)) {
                slot.results.value = slot.results.value.copy(
                    error = (error as? ApiException)?.message ?: "加载失败",
                )
            }
        } catch (_: SQLiteException) {
            currentCoroutineContext().ensureActive()
            if (slot.ownership.isCurrent(ticket)) {
                slot.results.value = slot.results.value.copy(error = MEMORY_STORAGE_READ_ERROR)
            }
        } finally {
            if (slot.ownership.isCurrent(ticket) && slot.results.value.loading) {
                slot.results.value = slot.results.value.copy(loading = false)
            }
        }
    }

    fun search() {
        focus.clearFocus()
        query = text.normalizeMemoryQuery()
        refresh++
    }

    LaunchedEffect(readScope, connected, sourceRefresh) {
        val ticket = sourceOwnership.next()
        if (!connected) {
            sourceLoading = false
            sourceFailed = true
            return@LaunchedEffect
        }
        sourceLoading = true
        sourceFailed = false
        try {
            val loaded = model.memorySources(scope = readScope)
            ensureActive()
            if (sourceOwnership.isCurrent(ticket)) {
                sources = loaded
                if (accessError == MEMORY_ACCESS_REFRESH_ERROR) accessError = null
            }
        } catch (_: IOException) {
            ensureActive()
            if (sourceOwnership.isCurrent(ticket)) {
                sourceFailed = true
            }
        } catch (_: SQLiteException) {
            ensureActive()
            if (sourceOwnership.isCurrent(ticket)) {
                sourceFailed = true
            }
        } finally {
            if (sourceOwnership.isCurrent(ticket)) {
                sourceLoading = false
            }
        }
    }
    val reading = anchorId == null && picker.isEmpty()
    LaunchedEffect(request, connected, reading) {
        if (!reading) return@LaunchedEffect
        if (connected) {
            if (!result.loaded) load(before = null)
        } else if (!result.loaded) {
            searchSlot.ownership.next()
            result = result.copy(loading = false, error = "连接后查看记忆")
        }
    }
    if (anchorId != null) {
        BackHandler { select(null) }
        NearbyPage(
            model = model,
            readScope = readScope,
            anchorId = anchorId,
            conversationId = conversationId,
            connected = connected,
            back = { select(null) },
            openChat = openChat.takeIf { canOpenChat },
        )
        return
    }
    if (picker == "source") {
        MemorySourcePage(
            sources = sources,
            currentId = conversationId ?: friend.conversationId,
            loading = sourceLoading,
            failed = sourceFailed,
            retry = if (connected) ({ sourceRefresh++ }) else null,
            back = { picker = "" },
            select = {
                picker = ""
                selectSource(it)
            },
        )
        return
    }
    if (picker == "date") {
        MemoryDatePage(
            start = start,
            end = end,
            back = { picker = "" },
            apply = { from, until ->
                start = from
                end = until
                picker = ""
            },
        )
        return
    }

    val sourceTitle = when (conversationId) {
        null -> "私聊"
        "moments" -> "朋友圈"
        else -> "群聊"
    }
    Header(title = "记忆", back = back)
    LazyColumn(Modifier.fillMaxSize().imePadding(), state = scroll) {
        item(key = "controls") {
            Column(Modifier.fillMaxWidth()) {
                val current = sources.firstOrNull { it.id == (conversationId ?: friend.conversationId) }
                SettingRow("记忆来源", value = current?.title ?: sourceTitle, click = {
                    sourceRefresh++
                    picker = "source"
                })

                if (current != null) SwitchRow(
                    label = if (current.kind == "shared_chat") "允许在私聊和个人群中使用" else "允许在其他会话使用",
                    checked = current.crossAllowed,
                    enabled = connected && !sourceLoading && savingSource == null,
                    modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
                    change = { allowed ->
                        if (
                            latestConnected &&
                            !sourceLoading &&
                            savingSource == null &&
                            latestReadScope == readScope &&
                            latestSourceId == current.id &&
                            sources.firstOrNull { it.id == current.id } == current
                        ) {
                            val requestScope = readScope
                            val targetId = current.id
                            savingSource = targetId
                            accessError = null
                            saves.launch {
                                try {
                                    val refreshed = model.setMemoryAccess(
                                        scope = requestScope,
                                        sourceId = targetId,
                                        allowed = allowed,
                                    )
                                    ensureActive()
                                    if (latestReadScope == requestScope) {
                                        if (!refreshed && latestSourceId == targetId) {
                                            accessError = MEMORY_ACCESS_REFRESH_ERROR
                                        }
                                        sourceRefresh++
                                    }
                                } catch (error: IOException) {
                                    ensureActive()
                                    if (latestReadScope == requestScope && latestSourceId == targetId) {
                                        accessError = (error as? ApiException)?.message ?: "记忆权限保存失败"
                                    }
                                } catch (_: SQLiteException) {
                                    ensureActive()
                                    if (latestReadScope == requestScope && latestSourceId == targetId) {
                                        accessError = "本机存储读取失败，未能保存"
                                    }
                                } finally {
                                    if (latestReadScope == requestScope && savingSource == targetId) {
                                        savingSource = null
                                    }
                                }
                            }
                        }
                    },
                )
                if (current != null && savingSource == current.id) LinearProgressIndicator(Modifier.fillMaxWidth())
                accessError?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.height(10.dp))
                SettingRow(
                    "日期",
                    value = start?.let {
                        val from = pickerDate(it)
                        if (it == end) from.toString() else "$from 至 ${pickerDate(checkNotNull(end))}"
                    } ?: "全部日期",
                    click = { picker = "date" },
                )
                Row(
                    Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextField(
                        value = text,
                        onValueChange = { text = it.take(1500) },
                        label = { Text("搜索${sourceTitle}记录") },
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.background,
                            unfocusedContainerColor = MaterialTheme.colorScheme.background,
                            focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                        ),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { search() }),
                    )
                    IconButton(onClick = { search() }, enabled = !result.loading) {
                        Icon(Icons.Outlined.Search, contentDescription = "搜索")
                    }
                }
                if (query.isNotBlank()) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        OptionSegments(listOf("关键词", "语义"), if (keyword) 0 else 1) {
                            val selected = it == 0
                            if (keyword != selected) {
                                keyword = selected
                                refresh++
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (query.isNotBlank()) "搜索结果" else sourceTitle,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge,
                )
                if (result.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                val status = when (result.semanticStatus) {
                    "keyword_only" -> if (result.keywordFallback) null else "语义检索暂不可用"
                    "pending", "partial" -> "语义索引构建中"
                    "partial_unavailable" -> "部分新记录等待建立语义索引"
                    else -> null
                }
                if (status != null) Text(
                    status,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (result.keywordFallback) Text(
                    "当前显示关键词结果",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                result.queryError?.let { reason ->
                    Text(reason, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (result.records.isEmpty() && !result.loading && result.error == null) {
            item {
                Text(
                    if (query.isBlank()) "暂无记录" else "没有找到相关记录",
                    modifier = Modifier.padding(20.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(result.records, key = { it.id }) { record ->
            RecordRow(record = record, open = { select(record.id) }, compact = true)
        }
        val error = result.error
        if (error != null)
            item {
                SettingRow(
                    title = error,
                    value = if (connected) "重试" else "",
                    click = if (connected) ({ if (!result.loading) scope.launch { load(before = result.nextBefore) } }) else null,
                )
            }
        else if (result.nextBefore != null)
            item {
                SettingRow(
                    title = "更早记录",
                    click =
                        if (result.loading || !connected) null
                        else {
                            { scope.launch { load(before = result.nextBefore) } }
                        },
                )
            }
    }
}

@Composable
private fun NearbyPage(
    model: AppViewModel,
    readScope: MemoryReadScope,
    anchorId: String,
    conversationId: String?,
    connected: Boolean,
    back: () -> Unit,
    openChat: (() -> Unit)?,
) {
    var loaded by remember(readScope, anchorId, conversationId) { mutableStateOf<List<MemoryRecord>?>(null) }
    var error by remember(readScope, anchorId, conversationId) { mutableStateOf<String?>(null) }
    var retry by remember(readScope, anchorId, conversationId) { mutableIntStateOf(0) }
    LaunchedEffect(readScope, anchorId, conversationId, retry, connected) {
        if (!connected || loaded != null) return@LaunchedEffect
        error = null
        try {
            val records = model.memoryNearby(
                scope = readScope,
                messageId = anchorId,
                conversationId = conversationId,
            )
            ensureActive()
            loaded = records
        } catch (_: IOException) {
            ensureActive()
            error = "加载失败"
        } catch (_: SQLiteException) {
            ensureActive()
            error = MEMORY_STORAGE_READ_ERROR
        }
    }
    val records = loaded
    Header(title = "附近记录", back = back)
    if (records == null && (error != null || !connected)) {
        SettingRow(
            title = if (connected) error ?: "加载失败" else "连接后查看附近记录",
            value = if (connected) "重试" else "",
            click = if (connected) ({ retry++ }) else null,
        )
    } else if (records == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else if (records.isEmpty()) {
        SettingRow(title = "暂无附近记录")
    } else {
        if (openChat != null) SettingRow(title = "在聊天中查看", click = openChat)
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            items(records, key = { it.id }) { row ->
                RecordRow(record = row, selected = row.id == anchorId)
            }
        }
    }
}

@Composable
private fun RecordRow(
    record: MemoryRecord,
    open: (() -> Unit)? = null,
    selected: Boolean = false,
    compact: Boolean = false,
) {
    val color =
        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = .10f)
        else MaterialTheme.colorScheme.surface
    Column(
        Modifier.fillMaxWidth()
            .background(color)
            .then(if (open == null) Modifier else Modifier.clickable(onClick = open))
            .padding(horizontal = 16.dp, vertical = 11.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (record.revoked) "${record.senderName}（已注销）" else record.senderName,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                messageTime(record.time, includeTime = true),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = record.excerpt ?: record.text,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = if (compact) 3 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
        record.transcriptSource?.let { source ->
            Text("转写 · ${source}", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    HorizontalDivider(modifier = Modifier.padding(start = 16.dp), thickness = .5.dp)
}
