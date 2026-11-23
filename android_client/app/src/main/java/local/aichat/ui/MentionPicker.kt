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

/** 同名时先显示公开身份或本人备注，再以稳定 ID 消除剩余冲突。 */
internal fun List<MentionOption>.distinctIdentities(): Map<String, String> =
    groupBy(MentionOption::name).values.filter { it.size > 1 }.flatMap { group ->
        val repeated = group.groupingBy { it.identity.orEmpty() }.eachCount()
        group.map { person ->
            val label = person.identity.orEmpty()
            val identity = if (label.isBlank() || repeated.getValue(label) > 1) {
                listOf(label, person.id.takeLast(6)).filter(String::isNotBlank).joinToString(" · ")
            } else label
            person.id to identity
        }
    }.toMap()

@Composable
internal fun MentionPicker(
    title: String,
    options: List<MentionOption>,
    dismiss: () -> Unit,
    select: (MentionOption) -> Unit,
    avatarData: @Composable (MentionOption) -> String? = { it.avatar },
) {
    var search by rememberSaveable { mutableStateOf("") }
    val identities = remember(options) { options.distinctIdentities() }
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
                        val note = listOfNotNull(person.detail, identities[person.id])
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
