package local.aichat.feature.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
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
import local.aichat.ui.SettingRow

/** 系统日期选择器按 UTC 表示日历日期，实际查询按设备所在日期取边界。 */
internal fun pickerDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate()

internal fun dateBoundary(millis: Long?, nextDay: Boolean = false): Instant? =
    millis?.let {
        pickerDate(it).plusDays(if (nextDay) 1 else 0).atStartOfDay(ZoneId.systemDefault()).toInstant()
    }

private enum class SourceFilter(val label: String) {
    All("全部"), Groups("群聊"), Left("已退出")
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
    val matches = remember(sources, term, type) {
        val matches = sources.filter {
            val eligible = when (type) {
                SourceFilter.All -> true
                SourceFilter.Groups -> it.isGroup
                SourceFilter.Left -> it.state == "left" || it.state == "dissolved"
            }
            eligible && it.title.contains(term, ignoreCase = true)
        }
        matches.sortedBy { it.isGroup }
    }
    BackHandler(onBack = back)
    Header(title = "选择记忆来源", back = back)
    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp)) {
            Field(search, { search = it }, "搜索来源", enabled = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SourceFilter.entries.forEach { filter ->
                    FilterChip(selected = filter == type, onClick = { type = filter }, label = { Text(filter.label) })
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) SettingRow("加载来源失败，重试", click = retry)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (!loading && !failed && matches.isEmpty()) {
                item { Text("没有匹配的来源", Modifier.padding(20.dp)) }
            }
            items(matches, key = MemorySource::id) { source ->
                val status = when {
                    source.id == currentId && source.state == "left" -> "已选 · 已退出"
                    source.id == currentId -> "已选"
                    source.state == "left" -> "已退出"
                    source.state == "dissolved" -> "已解散"
                    source.kind == "shared_chat" -> "共享群"
                    source.state == "inactive" -> "已停用"
                    else -> ""
                }
                SettingRow(
                    title = source.title,
                    value = status,
                    showChevron = false,
                    click = { select(source.conversationId) },
                )
                HorizontalDivider(Modifier.padding(start = 20.dp), thickness = .5.dp)
            }
        }
    }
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
