package local.aichat.data

import org.json.JSONObject

/** 按账号名查找返回的真人公开资料。 */
data class Person(val id: String, val username: String, val nickname: String, val avatar: String?) {
    companion object {
        fun from(value: JSONObject) = Person(
            id = value.getString("id"),
            username = value.getString("username"),
            nickname = value.getString("nickname"),
            avatar = value.optionalString("avatar"),
        )
    }
}

/** 真人关系按当前账号投影，停用和入口独立。 */
data class HumanContact(
    val peer: Person,
    val conversationId: String?,
    val active: Boolean,
    val visible: Boolean,
    val stopped: Boolean,
    val stoppedByMe: Boolean,
    val remark: String,
    val requestId: String?,
    val incoming: Boolean,
    val friendshipId: String?,
) {
    val id get() = peer.id
    val displayName get() = remark.ifBlank { peer.nickname }
    val state get() = if (!active) "removed" else if (stopped) "inactive" else "active"
    internal val historyAccess get() = HistoryAccess(state, generation = friendshipId).takeIf { visible }

    fun matchesName(term: String): Boolean =
        displayName.contains(term, ignoreCase = true) ||
            peer.nickname.contains(term, ignoreCase = true) ||
            peer.username.contains(term, ignoreCase = true)

    companion object {
        fun from(value: JSONObject) = HumanContact(
            peer = Person.from(value.getJSONObject("peer")),
            conversationId = value.optionalString("conversation_id"),
            active = value.getBoolean("active"),
            visible = value.getBoolean("visible"),
            stopped = value.getBoolean("stopped"),
            stoppedByMe = value.getBoolean("stopped_by_me"),
            remark = value.getString("remark"),
            requestId = value.optionalString("request_id"),
            incoming = value.getBoolean("incoming"),
            friendshipId = value.optionalString("friendship_id"),
        )
    }
}

data class ContactLookup(val peer: Person, val contact: HumanContact?)

internal enum class ContactAction { Open, Stopped, Accept, Pending, Add }

internal fun HumanContact?.availableAction(): ContactAction = when {
    this?.stopped == true -> ContactAction.Stopped
    this?.active == true -> ContactAction.Open
    this?.incoming == true -> ContactAction.Accept
    this?.requestId != null -> ContactAction.Pending
    else -> ContactAction.Add
}

enum class ContactChange { Stop, Resume, Delete, Remark }
