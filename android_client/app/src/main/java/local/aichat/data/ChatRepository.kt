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
        val value = accounts.command(session = session, path = "/v1/defaults", method = "GET")
        val limits = accounts.command(session = session, path = "/v1/activity-limits", method = "GET")
        accounts.commitProjection(session) {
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

    /** 创建回执先落入本地投影，打开新资料页时可以直接读取。 */
    suspend fun create(path: String, kind: String, body: JSONObject): JSONObject {
        val session = accounts.current()
        val result = accounts.command(session = session, path = path, method = "POST", body = body)
        accounts.commitProjection(session) { local.saveEntity(session, kind, result.getString("id"), result) }
        accounts.pullAfterWrite(session)
        return result
    }

    suspend fun findPerson(username: String): ContactLookup {
        val encoded = Uri.encode(username)
        val session = accounts.current()
        val result = accounts.command(session, "/v1/contacts/lookup?username=$encoded", "GET")
        val contact = result.optJSONObject("contact")
        if (contact != null) accounts.commitProjection(session) { local.saveRevisionedEntity(session, "contact", contact) }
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
        val result = accounts.command(session, path, method, body)
        accounts.commitProjection(session) { local.saveRevisionedEntity(session, "contact", result) }
        accounts.pullAfterWrite(session)
    }

}
