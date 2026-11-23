package local.aichat.ui

import local.aichat.data.ChatData
import local.aichat.data.GroupInfo
import local.aichat.data.SharedGroup

/** 会话名册为提及和群资料提供同一成员身份，两者可选择是否显示备注。 */
internal fun SharedGroup.mentionOptions(
    chat: ChatData, viewerId: String?, displayRemarks: Boolean = false,
): List<MentionOption> {
    val roster = members.associateBy { it.id }
    return orderedMembers(viewerId).map { member ->
        val remark = chat.displayName(member.id, "")
        MentionOption(
            id = member.id,
            name = if (displayRemarks) remark.ifBlank { member.displayName } else member.displayName,
            avatar = null,
            aliases = listOf(member.person.nickname, remark),
            detail = if (member.isRole) "AI 角色" else null,
            avatarId = member.avatarId,
            identity = member.person.username.takeIf(String::isNotBlank)
                ?: remark.takeIf { it.isNotBlank() && !displayRemarks }
                ?: member.creatorId?.let { roster[it]?.displayName }
                ?: member.person.nickname.takeIf { it != member.displayName },
        )
    }
}

internal fun GroupInfo.mentionOptions(chat: ChatData, displayRemarks: Boolean = false): List<MentionOption> {
    val roles = chat.friends.associateBy { it.id }
    return members.filter { it.active }.mapNotNull { member ->
        val friend = roles[member.roleId] ?: return@mapNotNull null
        MentionOption(
            id = friend.id,
            name = if (displayRemarks) displayName(friend) else groupName(friend),
            avatar = friend.avatar,
            aliases = listOf(friend.nickname, friend.remark),
            detail = "AI 角色",
            identity = friend.remark.takeIf { it.isNotBlank() && !displayRemarks }
                ?: friend.nickname.takeIf { it != groupName(friend) },
        )
    }
}
