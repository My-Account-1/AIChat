package local.aichat.feature.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import local.aichat.data.MemorySource
import local.aichat.ui.Field
import local.aichat.ui.Header
import local.aichat.ui.OptionSegments
import local.aichat.ui.SettingRow

/** 系统日期选择器按 UTC 表示日历日期，实际查询按设备所在日期取边界。 */
internal fun pickerDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate()

internal fun dateBoundary(millis: Long?, nextDay: Boolean = false): Instant? =
    millis?.let {
        pickerDate(it).plusDays(if (nextDay) 1 else 0).atStartOfDay(ZoneId.systemDefault()).toInstant()
    }

private enum class SourceFilter(val label: String) {
    All("全部"), Current("当前"), Archive("历史")
}

@Composable
internal fun MemorySourcePage(
    sources: List<MemorySource>,
    currentId: String,
    loading: Boolean,
    failed: Boolean,
    retry: () -> Unit,
    back: () -> Unit,
    select: (String?) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(SourceFilter.All) }
    val term = search.trim()
    val direct = sources.filterNot { it.isGroup }
    val groups = remember(sources, term, type) {
        sources.filter { source ->
            val archive = source.state in setOf("left", "dissolved")
            source.isGroup && source.title.contains(term, ignoreCase = true) && when (type) {
                SourceFilter.All -> true
                SourceFilter.Current -> !archive
                SourceFilter.Archive -> archive
            }
        }
    }
    BackHandler(onBack = back)
    Header(title = "选择记忆来源", back = back)
    Column(Modifier.fillMaxSize().imePadding()) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) SettingRow("加载来源失败，重试", click = retry)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(direct, key = MemorySource::id) { source ->
                MemorySourceRow(source, currentId, select)
            }
            if (sources.any { it.isGroup }) item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text("群聊", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Field(search, { search = it }, "搜索群聊", enabled = true)
                    Spacer(Modifier.height(4.dp))
                    OptionSegments(SourceFilter.entries.map { it.label }, type.ordinal) {
                        type = SourceFilter.entries[it]
                    }
                }
            }
            if (!loading && !failed && groups.isEmpty() && sources.any { it.isGroup }) {
                item { Text("没有匹配的群聊", Modifier.padding(20.dp)) }
            }
            items(groups, key = MemorySource::id) { source ->
                MemorySourceRow(source, currentId, select)
            }
        }
    }
}

@Composable
private fun MemorySourceRow(source: MemorySource, currentId: String, select: (String?) -> Unit) {
    val status = when (source.state) {
        "left" -> "已退出"
        "dissolved" -> "已解散"
        "inactive" -> "已停用"
        else -> if (source.kind == "shared_chat") "共享群" else ""
    }
    SettingRow(
        title = source.title,
        value = status,
        showChevron = false,
        trailing = if (source.id == currentId) ({
            Icon(Icons.Outlined.Check, contentDescription = "已选", tint = MaterialTheme.colorScheme.primary)
        }) else null,
        click = { select(source.conversationId) },
    )
    HorizontalDivider(Modifier.padding(start = 20.dp), thickness = .5.dp)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryDatePage(
    start: Long?,
    end: Long?,
    back: () -> Unit,
    apply: (Long?, Long?) -> Unit,
) {
    val dates = rememberDateRangePickerState(
        initialSelectedStartDateMillis = start,
        initialSelectedEndDateMillis = end,
    )
    BackHandler(onBack = back)
    Header(title = "选择日期", back = back) {
        TextButton(
            enabled = dates.selectedEndDateMillis != null,
            onClick = { apply(dates.selectedStartDateMillis, dates.selectedEndDateMillis) },
        ) { Text("确定") }
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).imePadding()) {
        DateRangePicker(state = dates, modifier = Modifier.weight(1f), title = null)
        if (start != null) SettingRow("清除日期筛选", click = { apply(null, null) })
    }
}
