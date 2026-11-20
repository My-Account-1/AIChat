package local.aichat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class MentionOption(
    val id: String, val name: String, val avatar: String?, val aliases: List<String>,
    val detail: String? = null, val avatarId: String? = null,
)

@Composable
internal fun MentionPicker(
    title: String,
    options: List<MentionOption>,
    dismiss: () -> Unit,
    select: (MentionOption) -> Unit,
    avatarData: @Composable (MentionOption) -> String? = { it.avatar },
) {
    var search by remember { mutableStateOf("") }
    val term = search.trim()
    val matches = options.filter {
        it.name.contains(term, ignoreCase = true) || it.aliases.any { alias -> alias.contains(term, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column {
                if (options.size >= 8) Field(search, { search = it }, "搜索成员", enabled = true)
                if (matches.isEmpty()) {
                    Text(if (term.isEmpty()) "没有可提及的好友" else "没有匹配的成员")
                }
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    items(matches, key = MentionOption::id) { person ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp)
                                .clickable { select(person) }.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(size = 34, imageData = avatarData(person))
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(person.name)
                                person.detail?.let { Text(it, style = androidx.compose.material3.MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
