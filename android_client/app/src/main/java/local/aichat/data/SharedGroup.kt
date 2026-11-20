package local.aichat.data

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** 成员代次用于重入后清除历史窗口，也用于核对成员操作。 */
data class SharedGroupMember(
    val person: Person, val nickname: String, val membershipId: String, val avatarId: String?,
    val creatorId: String?,
) {
    val id get() = person.id
    val displayName get() = nickname.ifBlank { person.nickname }
    val isRole get() = creatorId != null

    companion object {
        fun from(value: JSONObject) = SharedGroupMember(
            person = Person.from(value),
            nickname = value.getString("group_nickname"),
            membershipId = value.getString("membership_id"),
            avatarId = value.optionalString("avatar_id"),
            creatorId = value.optionalString("creator_id"),
        )
    }
}

data class SharedRoleSettings(
    val direct: Boolean,
    val autonomy: Boolean,
    val personalMemory: Boolean,
) {
    companion object {
        fun from(value: JSONObject) = SharedRoleSettings(
            direct = value.getBoolean("allow_direct"),
            autonomy = value.getBoolean("allow_autonomy"),
            personalMemory = value.getBoolean("allow_personal_memory"),
        )
    }
}

data class SharedGroup(
    val id: String,
    val title: String,
    val ownerId: String,
    val membershipId: String,
    val joinedSeq: Long,
    val cutoff: Long?,
    val state: String,
    val members: List<SharedGroupMember>,
    val roleSettings: Map<String, SharedRoleSettings>,
    val allowAutonomy: Boolean,
) {
    val active get() = cutoff == null
    fun allows(seq: Long) = cutoff == null || seq <= cutoff

    fun orderedMembers(viewerId: String?): List<SharedGroupMember> = members.sortedWith(
        compareBy({ it.id != ownerId }, { it.id != viewerId }, { !it.isRole }, { it.displayName }, { it.id }),
    )

    companion object {
        fun from(value: JSONObject): SharedGroup {
            val members = value.getJSONArray("members")
            val settings = value.optJSONObject("role_settings")
            return SharedGroup(
                id = value.getString("id"),
                title = value.getString("title"),
                ownerId = value.getString("owner_id"),
                membershipId = value.getString("membership_id"),
                joinedSeq = value.getLong("joined_seq"),
                cutoff = if (value.isNull("cutoff")) null else value.getLong("cutoff"),
                state = value.getString("state"),
                members = (0 until members.length()).map { SharedGroupMember.from(members.getJSONObject(it)) },
                roleSettings = settings?.keys()?.asSequence()?.associateWith {
                    SharedRoleSettings.from(settings.getJSONObject(it))
                }.orEmpty(),
                allowAutonomy = value.optBoolean("allow_autonomy"),
            )
        }
    }
}

enum class SharedMemberAction { Leave, Remove, Transfer }

data class MessageWindow(
    val messages: List<ChatMessage>,
    val older: Boolean,
    val newer: Boolean,
    val latestSeq: Long,
) {
    companion object {
        fun from(value: JSONObject) = MessageWindow(
            messages = value.historyMessages(),
            older = value.getBoolean("has_older"),
            newer = value.getBoolean("has_newer"),
            latestSeq = value.getLong("latest_seq"),
        )
    }
}

data class SharedSearch(val messages: List<ChatMessage>, val nextBefore: Long?)

private fun JSONObject.historyMessages(): List<ChatMessage> {
    val rows = getJSONArray("messages")
    return (0 until rows.length()).map { ChatMessage.from(rows.getJSONObject(it)) }
}

/** 群资料写入按修订号合并。实时事件与历史窗口各自推进。 */
internal class SharedGroupRepository(private val accounts: AccountRepository) {
    private val avatarLocks = Array(16) { Any() }

    private fun url(id: String) = "/v1/shared-groups/$id"

    private fun update(path: String, body: JSONObject, method: String = "POST"): SharedGroup {
        val session = checkNotNull(accounts.session)
        val value = accounts.command(session, path, method, body)
        accounts.local.saveRevisionedEntity(session, "shared_group", value)
        accounts.pullAfterWrite()
        return SharedGroup.from(value)
    }

    fun create(id: String, title: String, friends: Set<String>, roles: Set<String>) = update(
        path = "/v1/shared-groups",
        body = JSONObject().put("id", id).put("title", title)
            .put("friend_ids", JSONArray(friends.toList())).put("role_ids", JSONArray(roles.toList())),
    )

    fun invite(groupId: String, id: String, friends: Set<String>) = update(
        path = url(groupId) + "/invitations",
        body = JSONObject().put("id", id).put("friend_ids", JSONArray(friends.toList())),
    )

    fun edit(group: SharedGroup, field: String, value: Any) = update(
        path = url(group.id), method = "PATCH",
        body = JSONObject().put("membership_id", group.membershipId).put(field, value),
    )

    fun addRoles(group: SharedGroup, roles: Set<String>) = update(
        path = url(group.id) + "/roles",
        body = JSONObject().put("membership_id", group.membershipId).put("role_ids", JSONArray(roles.toList())),
    )

    fun editRole(groupId: String, member: SharedGroupMember, field: String, value: Any) = update(
        path = url(groupId) + "/roles/${member.id}", method = "PATCH",
        body = JSONObject().put("membership_id", member.membershipId).put(field, value),
    )

    fun manage(groupId: String, member: SharedGroupMember, action: SharedMemberAction) = update(
        path = url(groupId) + "/members/actions",
        body = JSONObject().put("action", action.name.lowercase())
            .put("target_id", member.id).put("membership_id", member.membershipId),
    )

    fun confirmation(id: String) =
        accounts.command(path = url(id) + "/dissolution-confirmation", method = "POST")

    fun dissolve(id: String, token: String) = update(
        path = url(id) + "/dissolve", body = JSONObject().put("confirmation_id", token),
    )

    fun avatar(groupId: String, avatarId: String): String = synchronized(avatarLocks[avatarId.hashCode() and 15]) {
        val session = checkNotNull(accounts.session)
        val cached = accounts.local.entity(session, "shared_avatar", avatarId)
        if (cached != null) return@synchronized cached.getString("avatar")
        val value = accounts.command(session, url(groupId) + "/avatars/$avatarId", "GET")
        accounts.local.saveEntity(session, "shared_avatar", avatarId, value)
        value.getString("avatar")
    }

    fun cachedHead(group: SharedGroup): MessageWindow? {
        val session = checkNotNull(accounts.session)
        val value = accounts.local.entity(session, "shared_head", group.id) ?: return null
        return value.takeIf { it.optString("membership_id") == group.membershipId }?.let(MessageWindow::from)
    }

    fun history(group: SharedGroup, before: Long?, after: Long?, anchor: String?): MessageWindow {
        val position = when {
            before != null -> "&before=$before"
            after != null -> "&after=$after"
            anchor != null -> "&anchor_id=${Uri.encode(anchor)}"
            else -> ""
        }
        val session = checkNotNull(accounts.session)
        val value = accounts.command(
            session = session, path = "/v1/conversations/${group.id}/messages?limit=40$position", method = "GET",
        )
        if (position.isEmpty()) {
            accounts.local.saveEntity(session, "shared_head", group.id, value.put("membership_id", group.membershipId))
        }
        return MessageWindow.from(value)
    }

    fun search(id: String?, query: String, before: Long?): SharedSearch {
        val position = before?.let { "&before=$it" }.orEmpty()
        val path = if (id == null) "/v1/conversations/shared-search" else "/v1/conversations/$id/messages/search"
        val value = accounts.command(
            path = "$path?query=${Uri.encode(query)}$position", method = "GET",
        )
        return SharedSearch(
            messages = value.historyMessages(),
            nextBefore = if (value.isNull("next_before")) null else value.getLong("next_before"),
        )
    }
}
