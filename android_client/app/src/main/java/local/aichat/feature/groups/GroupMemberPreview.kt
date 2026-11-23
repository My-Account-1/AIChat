package local.aichat.feature.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.aichat.data.ChatData
import local.aichat.data.SharedGroup
import local.aichat.ui.MentionOption

internal fun SharedGroup.mentionOptions(chat: ChatData, viewerId: String?, displayRemarks: Boolean = false): List<MentionOption> {
    val roster = members.associateBy { it.id }
    val friends = chat.friends.associateBy { it.id }
    val people = chat.contacts.associateBy { it.id }
    return orderedMembers(viewerId).map { member ->
        val remark = friends[member.id]?.remark.orEmpty().ifBlank { people[member.id]?.remark.orEmpty() }
        MentionOption(
            id = member.id,
            name = if (displayRemarks) chat.displayName(member.id, member.displayName) else member.displayName,
            avatar = null,
            aliases = listOf(member.person.nickname, remark),
            detail = if (member.isRole) "AI 角色" else null,
            avatarId = member.avatarId,
            identity = member.person.username.takeIf(String::isNotBlank)
                ?: remark.takeIf { it.isNotBlank() && (!displayRemarks || it != chat.displayName(member.id, member.displayName)) }
                ?: member.creatorId?.let { roster[it]?.displayName }
                ?: member.person.nickname.takeIf { it != member.displayName },
        )
    }
}

@Composable
internal fun GroupMemberPreview(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

@Composable
internal fun RowScope.MemberPreviewTile(
    name: String,
    identity: String? = null,
    open: () -> Unit,
    avatar: @Composable () -> Unit,
) {
    Column(
        Modifier.weight(1f, fill = false).width(68.dp).heightIn(min = 64.dp)
            .clickable(onClick = open).padding(vertical = 4.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        avatar()
        Text(name, Modifier.padding(top = 3.dp), textAlign = TextAlign.Center, maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        if (identity != null) {
            Text(identity, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
