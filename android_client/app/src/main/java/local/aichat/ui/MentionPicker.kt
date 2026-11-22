package local.aichat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal data class MentionOption(
    val id: String, val name: String, val avatar: String?, val aliases: List<String>,
    val detail: String? = null, val avatarId: String? = null, val identity: String? = null,
)

@Composable
internal fun MentionPicker(
    title: String,
    options: List<MentionOption>,
    dismiss: () -> Unit,
    select: (MentionOption) -> Unit,
    avatarData: @Composable (MentionOption) -> String? = { it.avatar },
) {
    var search by rememberSaveable { mutableStateOf("") }
    val repeated = remember(options) { options.groupingBy { it.name }.eachCount() }
    val term = search.trim()
    val matches = options.filter {
        it.name.contains(term, ignoreCase = true) || it.identity?.contains(term, ignoreCase = true) == true ||
            it.aliases.any { alias -> alias.contains(term, ignoreCase = true) }
    }
    val rows: @Composable (Modifier) -> Unit = { modifier ->
        LazyColumn(modifier) {
            if (matches.isEmpty()) item {
                Text("没有匹配的成员", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(matches, key = MentionOption::id) { person ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 54.dp)
                        .clickable { select(person) }.padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(size = 36, imageData = avatarData(person))
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(person.name, color = MaterialTheme.colorScheme.onSurface)
                        val identity = if (repeated.getValue(person.name) > 1) {
                            val label = person.identity.orEmpty()
                            val ambiguous = options.count { it.name == person.name && it.identity.orEmpty() == label } > 1
                            if (ambiguous || label.isBlank()) listOf(label, person.id.takeLast(6)).filter(String::isNotBlank)
                                .joinToString(" · ") else label
                        } else null
                        val note = listOfNotNull(person.detail, identity)
                        if (note.isNotEmpty()) Text(note.joinToString(" · "),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).imePadding()) {
            Header(title = title, back = dismiss)
            Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                CompactSearch(search, { search = it }, "搜索成员")
            }
            rows(Modifier.weight(1f))
        }
    }
}
