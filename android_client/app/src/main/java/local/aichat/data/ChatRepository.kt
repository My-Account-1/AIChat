package local.aichat.data

import android.net.Uri
import org.json.JSONObject

/** 聊天指令与离线待发送事实在账号连接之上协作。 */
class ChatRepository(private val accounts: AccountRepository) {
    private val projection = ChatProjection(accounts.local)
    private val local
        get() = accounts.local

    fun cached(session: Session? = accounts.session): ChatData = projection.read(session)

    internal suspend fun syncDefaults(session: Session) {
        val scope = accounts.projectionScope(session)
        val value = accounts.command(session = session, path = "/v1/defaults", method = "GET")
        val limits = accounts.command(session = session, path = "/v1/activity-limits", method = "GET")
        accounts.commitProjection(scope) {
            local.saveEntity(session, "defaults", session.accountId, value)
            local.saveEntity(session, "activity_limits", session.accountId, limits)
        }
    }

    suspend fun command(path: String, method: String, body: JSONObject? = null): JSONObject {
        val session = accounts.current()
        val result = accounts.command(session, path, method, body)
        accounts.pullAfterWrite(session)
        return result
    }

    /** 个人群的各项操作共用正式资料回执。 */
    suspend fun groupCommand(path: String, method: String, body: JSONObject): JSONObject =
        accounts.writeConfirmed(path = path, method = method, kind = SyncKind.Group, body = body)

    /** 创建回执先落入本地投影，打开新资料页时可以直接读取。 */
    suspend fun create(path: String, kind: String, body: JSONObject): JSONObject {
        val session = accounts.current()
        val result = accounts.projectionCommand(
            scope = accounts.projectionScope(session), path = path, method = "POST", body = body,
        ) { local.saveEntity(session, kind, it.getString("id"), it) }
        accounts.pullAfterWrite(session)
        return result
    }

    suspend fun findPerson(username: String): ContactLookup {
        val encoded = Uri.encode(username)
        val session = accounts.current()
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

    suspend fun requestContact(peerId: String, requestId: String) = contactCommand(
        path = "/v1/contacts/requests",
        method = "POST",
        body = JSONObject().put("id", requestId).put("peer_id", peerId),
    )

    suspend fun acceptContact(requestId: String) = contactCommand(
        path = "/v1/contacts/requests/$requestId/accept",
        method = "POST",
        body = JSONObject(),
    )

    suspend fun changeContact(contact: HumanContact, change: ContactChange, remark: String) = contactCommand(
        path = "/v1/contacts/${contact.id}",
        method = "PATCH",
        body = JSONObject().put("action", change.name.lowercase())
            .put("friendship_id", contact.friendshipId).put("remark", remark),
    )

    private suspend fun contactCommand(path: String, method: String, body: JSONObject) {
        val session = accounts.current()
        accounts.projectionCommand(
            scope = accounts.projectionScope(session), path = path, method = method, body = body,
        ) { local.saveRevisionedEntity(session, "contact", it) }
        accounts.pullAfterWrite(session)
    }

}
