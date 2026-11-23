package local.aichat.feature.memory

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
import kotlinx.coroutines.launch
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.Friend
import local.aichat.data.MemoryRecord
import local.aichat.data.MemorySource
import local.aichat.ui.Header
import local.aichat.ui.OptionSegments
import local.aichat.ui.SettingRow
import local.aichat.ui.SwitchRow
import local.aichat.ui.messageTime

internal data class MemoryQuery(
    val role: String,
    val source: String?,
    val term: String,
    val keyword: Boolean,
    val start: Long?,
    val end: Long?,
    val revision: Long,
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

/** 结果随导航条目保留，查询条件改变时重新加载。 */
internal class MemorySearchState {
    private var query: MemoryQuery? = null
    private var results = mutableStateOf(MemoryResults())

    fun resultsFor(request: MemoryQuery): MutableState<MemoryResults> {
        if (query != request) {
            query = request
            results = mutableStateOf(MemoryResults())
        }
        return results
    }
}

/** 按来源和时间浏览角色记忆，选择记录后展开同一来源的上下文。 */
@Composable
internal fun MemoryScreen(
    friend: Friend,
    anchorId: String?,
    conversationId: String?,
    model: AppViewModel,
    searchState: MemorySearchState,
    connected: Boolean,
    revision: Long,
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
    val request = MemoryQuery(friend.id, conversationId, query, keyword, start, end, revision, refresh)
    var result by remember(request, searchState) { searchState.resultsFor(request) }
    var sources by remember(friend.id, revision) { mutableStateOf(emptyList<MemorySource>()) }
    var sourceLoading by remember(friend.id) { mutableStateOf(true) }
    var sourceFailed by remember(friend.id) { mutableStateOf(false) }
    val scope = key(request, connected) {
        rememberCoroutineScope()
    }
    val saves = rememberCoroutineScope()
    var savingSource by remember(friend.id) { mutableStateOf<String?>(null) }
    var accessError by remember(friend.id, conversationId) { mutableStateOf<String?>(null) }
    val scroll = key(request) { rememberLazyListState() }
    val focus = LocalFocusManager.current

    suspend fun load(before: Long?) {
        if (before != null && result.loading) return
        result = result.copy(loading = true, error = null)
        try {
            val page =
                model.memoryPage(
                    roleId = request.role,
                    query = request.term,
                    keyword = request.keyword || (before != null && result.keywordFallback),
                    before = before,
                    conversationId = request.source,
                    start = dateBoundary(request.start),
                    end = dateBoundary(request.end, nextDay = true),
                )
            result = MemoryResults(
                records = if (before == null) page.records
                else (result.records + page.records).distinctBy(MemoryRecord::id),
                nextBefore = page.nextBefore,
                semanticStatus = page.semanticStatus,
                queryError = if (before == null) page.queryError else result.queryError,
                keywordFallback = page.keywordFallback || (before != null && result.keywordFallback),
                loaded = true,
                loading = false,
            )
        } catch (error: IOException) {
            result = result.copy(error = (error as? ApiException)?.message ?: "加载失败")
        } finally {
            if (result.loading) result = result.copy(loading = false)
        }
    }

    fun search() {
        focus.clearFocus()
        query = text.trim()
        refresh++
    }

    LaunchedEffect(friend.id, connected, sourceRefresh, revision) {
        if (!connected) {
            sourceLoading = false
            sourceFailed = true
            return@LaunchedEffect
        }
        sourceLoading = true
        sourceFailed = false
        try {
            sources = model.memorySources(friend.id)
        } catch (_: IOException) {
            sourceFailed = true
        } finally {
            sourceLoading = false
        }
    }
    val reading = anchorId == null && picker.isEmpty()
    LaunchedEffect(request, connected, reading) {
        if (!reading) return@LaunchedEffect
        if (connected) {
            if (!result.loaded) load(before = null)
        } else if (!result.loaded) result = result.copy(loading = false, error = "连接后查看记忆")
    }
    if (anchorId != null) {
        BackHandler { select(null) }
        NearbyPage(
            model = model,
            roleId = friend.id,
            anchorId = anchorId,
            conversationId = conversationId,
            revision = revision,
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
                    enabled = connected && savingSource == null,
                    modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
                    change = { allowed ->
                        if (savingSource == null) {
                            savingSource = current.id
                            accessError = null
                            saves.launch {
                                try {
                                    model.setMemoryAccess(friend.id, current.id, allowed)
                                    sources = sources.map { if (it.id == current.id) it.copy(crossAllowed = allowed) else it }
                                } catch (error: IOException) {
                                    accessError = (error as? ApiException)?.message ?: "记忆权限保存失败"
                                } finally {
                                    savingSource = null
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
    roleId: String,
    anchorId: String,
    conversationId: String?,
    revision: Long,
    connected: Boolean,
    back: () -> Unit,
    openChat: (() -> Unit)?,
) {
    var records by remember(anchorId, revision) { mutableStateOf(emptyList<MemoryRecord>()) }
    var failed by remember(anchorId, revision) { mutableStateOf(false) }
    var retry by remember(anchorId) { mutableIntStateOf(0) }
    LaunchedEffect(anchorId, retry, revision, connected) {
        if (!connected) {
            failed = true
            return@LaunchedEffect
        }
        failed = false
        try {
            records =
                model.memoryNearby(
                    roleId = roleId,
                    messageId = anchorId,
                    conversationId = conversationId,
                )
        } catch (_: IOException) {
            failed = true
        }
    }
    Header(title = "附近记录", back = back)
    if (failed) {
        SettingRow(
            title = if (connected) "加载失败" else "连接后查看附近记录",
            value = if (connected) "重试" else "",
            click = if (connected) ({ retry++ }) else null,
        )
    } else if (records.isEmpty()) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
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
