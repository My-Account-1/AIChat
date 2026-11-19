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
import local.aichat.data.Friend

@Composable
internal fun MentionPicker(
    title: String,
    friends: List<Friend>,
    name: (Friend) -> String,
    dismiss: () -> Unit,
    select: (Friend) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val term = search.trim()
    val matches = friends.filter { it.matchesName(term, name(it)) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column {
                if (friends.size >= 8) Field(search, { search = it }, "搜索成员", enabled = true)
                if (matches.isEmpty()) {
                    Text(if (term.isEmpty()) "没有可提及的好友" else "没有匹配的成员")
                }
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    items(matches, key = Friend::id) { friend ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp)
                                .clickable { select(friend) }.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(size = 34, imageData = friend.avatar)
                            Spacer(Modifier.width(12.dp))
                            Text(name(friend))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
