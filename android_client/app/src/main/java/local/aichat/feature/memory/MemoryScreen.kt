package local.aichat.feature.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import local.aichat.data.Friend
import local.aichat.data.MemoryRecord
import local.aichat.data.MemorySource
import local.aichat.ui.Header
import local.aichat.ui.SettingRow
import local.aichat.ui.messageTime

/** 按来源和时间浏览角色记忆，选择记录后展开同一来源的上下文。 */
@Composable
internal fun MemoryScreen(
    friend: Friend,
    anchorId: String?,
    conversationId: String?,
    model: AppViewModel,
    back: () -> Unit,
    select: (String?) -> Unit,
    selectSource: (String?) -> Unit,
    openChat: () -> Unit,
) {
    var text by rememberSaveable(friend.id, conversationId) { mutableStateOf("") }
    var query by rememberSaveable(friend.id, conversationId) { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var records by
        remember(friend.id, conversationId, query, refresh) {
            mutableStateOf(emptyList<MemoryRecord>())
        }
    var sources by remember(friend.id) { mutableStateOf(emptyList<MemorySource>()) }
    var nextBefore by remember(friend.id, conversationId, query, refresh) { mutableStateOf<Long?>(null) }
    var loading by remember(friend.id, conversationId, query, refresh) { mutableStateOf(true) }
    var failed by remember(friend.id, conversationId, query, refresh) { mutableStateOf(false) }
    val scope = key(friend.id, conversationId, query, refresh) { rememberCoroutineScope() }
    val focus = LocalFocusManager.current

    suspend fun load(before: Long?) {
        loading = true
        failed = false
        try {
            val page =
                model.memoryPage(
                    roleId = friend.id,
                    query = query,
                    before = before,
                    conversationId = conversationId,
                )
            records = if (before == null) page.records else records + page.records
            nextBefore = page.nextBefore
        } catch (_: IOException) {
            failed = true
        } finally {
            loading = false
        }
    }

    fun search() {
        focus.clearFocus()
        query = text.trim()
        refresh++
    }

    LaunchedEffect(friend.id, conversationId, refresh) {
        try {
            sources = model.memorySources(friend.id)
        } catch (_: IOException) {
            sources = emptyList()
        }
    }
    LaunchedEffect(friend.id, conversationId, query, refresh) { load(before = null) }
    if (anchorId != null) {
        BackHandler { select(null) }
        NearbyPage(
            model = model,
            roleId = friend.id,
            anchorId = anchorId,
            conversationId = conversationId,
            back = { select(null) },
            openChat = openChat,
        )
        return
    }

    val sourceTitle = when (conversationId) {
        null -> "私聊"
        "moments" -> "朋友圈"
        else -> "群聊"
    }
    Header(title = "记忆", back = back)
    Column(Modifier.fillMaxSize().imePadding()) {
        if (sources.size > 1) {
            LazyRow(
                Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(sources, key = { it.id }) { source ->
                    FilterChip(
                        selected = (conversationId ?: friend.conversationId) == source.id,
                        onClick = { selectSource(source.id.takeIf { source.separate }) },
                        label = {
                            Text(if (source.left) "${source.title} · 已退出" else source.title)
                        },
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(1500) },
                label = { Text("搜索${sourceTitle}记录") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search() }),
            )
            IconButton(onClick = { search() }, enabled = !loading) {
                Icon(Icons.Outlined.Search, contentDescription = "搜索")
            }
        }
        Text(
            text = if (query.isNotBlank()) "搜索结果" else sourceTitle,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge,
        )
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (records.isEmpty() && !loading && !failed) {
                item {
                    Text(
                        if (query.isBlank()) "暂无记录" else "没有找到相关记录",
                        modifier = Modifier.padding(20.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(records, key = { it.id }) { record ->
                RecordRow(record = record, open = { select(record.id) }, compact = true)
            }
            if (failed)
                item { SettingRow(title = "加载失败，重试", click = { scope.launch { load(null) } }) }
            else if (nextBefore != null)
                item {
                    SettingRow(
                        title = "更早记录",
                        click =
                            if (loading) null
                            else {
                                { scope.launch { load(before = nextBefore) } }
                            },
                    )
                }
        }
    }
}

@Composable
private fun NearbyPage(
    model: AppViewModel,
    roleId: String,
    anchorId: String,
    conversationId: String?,
    back: () -> Unit,
    openChat: () -> Unit,
) {
    var records by remember(anchorId) { mutableStateOf(emptyList<MemoryRecord>()) }
    var failed by remember(anchorId) { mutableStateOf(false) }
    var retry by remember(anchorId) { mutableIntStateOf(0) }
    LaunchedEffect(anchorId, retry) {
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
        SettingRow(title = "加载失败，重试", click = { retry++ })
    } else if (records.isEmpty()) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        if (conversationId != "moments") SettingRow(title = "在聊天中查看", click = openChat)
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
    }
    HorizontalDivider(modifier = Modifier.padding(start = 16.dp), thickness = .5.dp)
}
