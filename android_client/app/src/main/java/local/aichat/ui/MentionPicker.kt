package local.aichat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            if (friends.isEmpty()) Text("没有可提及的好友")
            else LazyColumn(Modifier.heightIn(max = 300.dp)) {
                items(friends, key = Friend::id) { friend ->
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
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
