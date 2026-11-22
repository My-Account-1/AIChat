package local.aichat.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.aichat.data.ReplyFailure

@Composable
internal fun ReplyStatus(
    failures: List<ReplyFailure>, busy: Boolean, name: (String, String) -> String, retry: (String, String) -> Unit,
) {
    if (failures.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val label = if (failures.size == 1) "${name(failures[0].roleId, failures[0].name)} 暂时无法回复"
        else "${failures.size} 个角色暂时无法回复"
        Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { open = true }) { Text("查看") }
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("角色回复") },
        text = {
            LazyColumn(Modifier.heightIn(max = 340.dp)) {
                items(failures, key = { it.roleId }) { failure ->
                    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(name(failure.roleId, failure.name))
                            Text(failure.text, style = MaterialTheme.typography.bodySmall)
                        }
                        if (failure.failureId != null) TextButton(enabled = !busy, onClick = {
                            open = false
                            retry(failure.roleId, failure.failureId)
                        }) { Text("重试") }
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("关闭") } },
    )
}

@Composable
internal fun FailedTextActions(hasDraft: Boolean, dismiss: () -> Unit, retry: () -> Unit, restore: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("消息发送失败") },
        text = {
            Column {
                if (hasDraft) Text("恢复这条消息会替换当前草稿。")
                TextButton(onClick = restore) { Text("恢复到输入框") }
                TextButton(onClick = retry) { Text("重试") }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
