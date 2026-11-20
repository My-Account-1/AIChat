package local.aichat.feature.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.launch
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.ChatMessage
import local.aichat.data.SharedGroup
import local.aichat.ui.*

@Composable
internal fun SharedHistorySearch(
    group: SharedGroup, model: AppViewModel, back: () -> Unit, open: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var submission by rememberSaveable { mutableIntStateOf(0) }
    val focus = LocalFocusManager.current
    Header(title = "查找聊天记录", back = back)
    Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
        Field(value = text, change = { text = it.take(200) }, label = "消息或文件名", enabled = true)
        Spacer(Modifier.height(8.dp))
        PrimaryButton(text = "搜索", busy = false, enabled = text.isNotBlank()) {
            focus.clearFocus()
            query = text.trim()
            submission++
        }
    }
    key(group.membershipId, group.cutoff, submission) {
        SearchResults(group = group, model = model, query = query, open = open)
    }
}

@Composable
private fun SearchResults(group: SharedGroup, model: AppViewModel, query: String, open: (String) -> Unit) {
    var rows by remember { mutableStateOf(emptyList<ChatMessage>()) }
    var before by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun load(position: Long?) {
        loading = true
        error = null
        try {
            val page = model.searchShared(group.id, query, position)
            rows = (rows + page.messages).distinctBy(ChatMessage::id)
            before = page.nextBefore
        } catch (failure: IOException) {
            error = (failure as? ApiException)?.message ?: "搜索失败"
        } finally {
            loading = false
        }
    }
    if (query.isEmpty()) return
    LaunchedEffect(query) { load(null) }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        items(rows.filter { group.allows(it.seq) }, key = { it.id }) { message ->
            Column(Modifier.fillMaxWidth().clickable { open(message.id) }.padding(16.dp)) {
                Text(message.text.ifBlank { message.links.asset?.name.orEmpty() }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "${message.senderName}  ${messageTime(message.createdAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(thickness = 0.5.dp)
        }
        if (!loading) item {
            val detail = error
            when {
                detail != null -> SettingRow(detail, value = "重试", click = { scope.launch { load(before) } })
                before != null -> SettingRow("更早结果", click = { scope.launch { load(before) } })
                rows.isEmpty() -> Text("没有找到相关记录", Modifier.padding(18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
