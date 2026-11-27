package local.aichat.data

import android.net.Uri
import org.json.JSONObject

/** 聊天指令与离线待发送事实在账号连接之上协作。 */
class ChatRepository(private val accounts: AccountRepository) {
    private val projection = ChatProjection(accounts.local)
    internal val history = ChatHistory(accounts, projection)
    private val local
        get() = accounts.local

    fun cached(session: Session? = accounts.session): ChatData = local.readProjection { projection.read(session) }

    internal suspend fun syncDefaults(session: Session) {
        val scope = accounts.projectionScope(session)
        val value = accounts.command(session = session, path = "/v1/defaults", method = "GET")
        val limits = accounts.command(session = session, path = "/v1/activity-limits", method = "GET")
        accounts.commitProjection(scope) {
            local.saveConfirmedProjection(session, SyncKind.Defaults, value)
            local.saveConfirmedProjection(session, SyncKind.ActivityLimits, limits)
        }
    }

    /** 个人群的各项操作共用正式资料回执。 */
    suspend fun groupCommand(path: String, method: String, body: JSONObject, session: Session): JSONObject =
        accounts.writeConfirmed(path = path, method = method, kind = SyncKind.Group, body = body, expected = session)

    suspend fun roleCommand(path: String, method: String, body: JSONObject, session: Session): JSONObject =
        accounts.writeConfirmed(path = path, method = method, kind = SyncKind.Role, body = body, expected = session)

    suspend fun presetCommand(path: String, method: String, body: JSONObject, session: Session): JSONObject =
        accounts.writeConfirmed(path = path, method = method, kind = SyncKind.Preset, body = body, expected = session)

    suspend fun deletePreset(id: String, session: Session) =
        accounts.writeConfirmed(path = "/v1/presets/$id", method = "DELETE", kind = SyncKind.PresetDeleted, expected = session)

    suspend fun saveDefaults(body: JSONObject, session: Session) =
        accounts.writeConfirmed(path = "/v1/defaults", method = "PUT", kind = SyncKind.Defaults, body = body, expected = session)

    suspend fun saveActivityLimits(body: JSONObject, session: Session) =
        accounts.writeConfirmed(path = "/v1/activity-limits", method = "PUT", kind = SyncKind.ActivityLimits, body = body, expected = session)

    suspend fun findPerson(username: String, session: Session): ContactLookup {
        val encoded = Uri.encode(username)
        val result = accounts.projectionCommand(
            scope = accounts.projectionScope(session), path = "/v1/contacts/lookup?username=$encoded", method = "GET",
        ) {
            it.optJSONObject("contact")?.let { contact -> local.saveRevisionedEntity(session, "contact", contact) }
        }
        val contact = result.optJSONObject("contact")
        return ContactLookup(
            peer = Person.from(result.getJSONObject("peer")),
            contact = contact?.let(HumanContact::from),
        )
    }

    suspend fun requestContact(peerId: String, requestId: String, session: Session) = contactCommand(
        path = "/v1/contacts/requests",
        method = "POST",
        body = JSONObject().put("id", requestId).put("peer_id", peerId),
        session = session,
    )

    suspend fun acceptContact(requestId: String, session: Session) = contactCommand(
        path = "/v1/contacts/requests/$requestId/accept",
        method = "POST",
        body = JSONObject(),
        session = session,
    )

    suspend fun changeContact(contact: HumanContact, change: ContactChange, remark: String, session: Session) = contactCommand(
        path = "/v1/contacts/${contact.id}",
        method = "PATCH",
        body = JSONObject().put("action", change.name.lowercase())
            .put("friendship_id", contact.friendshipId).put("remark", remark),
        session = session,
    )

    private suspend fun contactCommand(
        path: String,
        method: String,
        body: JSONObject,
        session: Session,
    ) {
        accounts.projectionCommand(
            scope = accounts.projectionScope(session), path = path, method = method, body = body,
        ) { local.saveRevisionedEntity(session, "contact", it) }
        accounts.pullAfterWrite(session)
    }

}
