package local.aichat.data

import android.database.sqlite.SQLiteException
import org.json.JSONArray
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.json.JSONObject

/** 成员代次用于重入后清除历史窗口，也用于核对成员操作。 */
data class SharedGroupMember(
    val person: Person, val nickname: String, val membershipId: String, val avatarId: String?,
    val creatorId: String?,
) {
    val id get() = person.id
    val displayName get() = nickname.ifBlank { person.nickname }
    val isRole get() = creatorId != null

}

@Serializable
data class SharedRoleSettings(
    @SerialName("allow_direct") val direct: Boolean,
    @SerialName("allow_autonomy") val autonomy: Boolean,
    @SerialName("allow_personal_memory") val personalMemory: Boolean,
)

@Serializable
private data class SharedMemberWire(
    val id: String,
    val username: String,
    val nickname: String,
    @SerialName("group_nickname") val groupNickname: String,
    @SerialName("membership_id") val membershipId: String,
    @SerialName("avatar_id") val avatarId: String?,
    @SerialName("creator_id") val creatorId: String? = null,
) {
    fun member() = SharedGroupMember(
        person = Person(id = id, username = username, nickname = nickname, avatar = null),
        nickname = groupNickname,
        membershipId = membershipId,
        avatarId = avatarId,
        creatorId = creatorId,
    )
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
    val remainingRoles: Int,
) {
    val active get() = cutoff == null

    fun ownedBy(accountId: String?): Boolean = active && ownerId == accountId

    fun canManageRole(accountId: String?, roleId: String): Boolean =
        active && members.any { it.id == roleId && it.isRole } && (roleId in roleSettings || ownedBy(accountId))

    fun orderedMembers(viewerId: String?): List<SharedGroupMember> = members.sortedWith(
        compareBy({ it.id != ownerId }, { it.id != viewerId }, { !it.isRole }, { it.displayName }, { it.id }),
    )

    companion object {
        fun from(value: JSONObject): SharedGroup {
            val wire = wireJson.decodeFromString<SharedGroupWire>(value.toString())
            return SharedGroup(
                id = wire.id,
                title = wire.title,
                ownerId = wire.ownerId,
                membershipId = wire.membershipId,
                joinedSeq = wire.joinedSeq,
                cutoff = wire.cutoff,
                state = wire.state,
                members = wire.members.map(SharedMemberWire::member),
                roleSettings = wire.roleSettings,
                allowAutonomy = wire.allowAutonomy,
                remainingRoles = wire.remainingRoles,
            )
        }
    }
}

@Serializable
private data class SharedGroupWire(
    val id: String,
    val title: String,
    @SerialName("owner_id") val ownerId: String,
    @SerialName("membership_id") val membershipId: String,
    @SerialName("joined_seq") val joinedSeq: Long,
    val cutoff: Long?,
    val state: String,
    val members: List<SharedMemberWire>,
    @SerialName("role_settings") val roleSettings: Map<String, SharedRoleSettings> = emptyMap(),
    @SerialName("allow_autonomy") val allowAutonomy: Boolean = false,
    @SerialName("remaining_roles") val remainingRoles: Int = 0,
)

enum class SharedMemberAction { Leave, Remove, Transfer }

/** 群资料写入按修订号合并。实时事件与历史窗口各自推进。 */
internal class SharedGroupRepository(private val accounts: AccountRepository) {
    private val avatarLocks = Array(16) { Mutex() }

    private fun url(id: String) = "/v1/shared-groups/$id"

    private suspend fun update(
        path: String,
        body: JSONObject,
        method: String = "POST",
        session: Session,
    ): SharedGroup {
        val value = accounts.projectionCommand(
            scope = accounts.projectionScope(session), path = path, method = method, body = body,
        ) { accounts.local.saveRevisionedEntity(session, "shared_group", it) }
        accounts.pullAfterWrite(session)
        return SharedGroup.from(value)
    }

    suspend fun create(id: String, title: String, friends: Set<String>, roles: Set<String>, session: Session) = update(
        session = session,
        path = "/v1/shared-groups",
        body = JSONObject().put("id", id).put("title", title)
            .put("friend_ids", JSONArray(friends.toList())).put("role_ids", JSONArray(roles.toList())),
    )

    internal suspend fun invite(group: SharedGroup, id: String, friends: Set<String>, session: Session) = update(
        path = url(group.id) + "/invitations", session = session,
        body = JSONObject().put("id", id).put("friend_ids", JSONArray(friends.toList()))
            .put("membership_id", group.membershipId),
    )

    suspend fun edit(group: SharedGroup, field: String, value: Any, session: Session) = update(
        session = session,
        path = url(group.id), method = "PATCH",
        body = JSONObject().put("membership_id", group.membershipId).put(field, value),
    )

    suspend fun addRoles(group: SharedGroup, roles: Set<String>, session: Session) = update(
        session = session,
        path = url(group.id) + "/roles",
        body = JSONObject().put("membership_id", group.membershipId).put("role_ids", JSONArray(roles.toList())),
    )

    suspend fun editRole(group: SharedGroup, member: SharedGroupMember, field: String, value: Any, session: Session) = update(
        session = session,
        path = url(group.id) + "/roles/${member.id}", method = "PATCH",
        body = JSONObject()
            .put("membership_id", member.membershipId)
            .put("actor_membership_id", group.membershipId)
            .put(field, value),
    )

    suspend fun manage(group: SharedGroup, member: SharedGroupMember, action: SharedMemberAction, session: Session) = update(
        session = session,
        path = url(group.id) + "/members/actions",
        body = JSONObject().put("action", action.name.lowercase())
            .put("target_id", member.id).put("membership_id", member.membershipId)
            .put("actor_membership_id", group.membershipId),
    )

    internal suspend fun confirmation(id: String, session: Session) =
        accounts.command(session = session, path = url(id) + "/dissolution-confirmation", method = "POST")

    internal suspend fun dissolve(id: String, token: String, session: Session) = update(
        path = url(id) + "/dissolve", body = JSONObject().put("confirmation_id", token), session = session,
    )

    suspend fun avatar(session: Session, groupId: String, avatarId: String): String = avatarLocks[avatarId.hashCode() and 15].withLock {
        accounts.requireCurrent(session)
        val cached = accounts.local.entity(session, "shared_avatar", avatarId)
        if (cached != null) {
            accounts.requireCurrent(session)
            return@withLock cached.getString("avatar")
        }
        val value = accounts.command(session, url(groupId) + "/avatars/$avatarId", "GET")
        val avatar = value.getString("avatar")
        accounts.commit(session) {
            try {
                accounts.local.saveEntity(session, "shared_avatar", avatarId, value)
            } catch (error: SQLiteException) {
                if (!error.isTransientCacheWriteFailure()) throw error
            }
        }
        avatar
    }
}
