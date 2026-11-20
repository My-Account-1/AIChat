package local.aichat.data

import android.net.Uri
import org.json.JSONObject

/** 聊天指令与离线待发送事实在账号连接之上协作。 */
class ChatRepository(private val accounts: AccountRepository) {
    private val projection = ChatProjection(accounts.local)
    private val local
        get() = accounts.local

    fun cached(session: Session? = accounts.session): ChatData = projection.read(session)

    fun syncDefaults() {
        val session = accounts.session ?: return
        val value = accounts.command(path = "/v1/defaults", method = "GET")
        local.saveEntity(session, "defaults", session.accountId, value)
        val limits = accounts.command(path = "/v1/activity-limits", method = "GET")
        local.saveEntity(session, "activity_limits", session.accountId, limits)
    }

    fun command(path: String, method: String, body: JSONObject? = null): JSONObject {
        val result = accounts.command(path, method, body)
        accounts.pullAfterWrite()
        return result
    }

    /** 创建回执先落入本地投影，打开新资料页时可以直接读取。 */
    fun create(path: String, kind: String, body: JSONObject): JSONObject {
        val session = checkNotNull(accounts.session)
        val result = accounts.command(path = path, method = "POST", body = body)
        local.saveEntity(session, kind, result.getString("id"), result)
        accounts.pullAfterWrite()
        return result
    }

    fun findPerson(username: String): ContactLookup {
        val encoded = Uri.encode(username)
        val result = accounts.command(path = "/v1/contacts/lookup?username=$encoded", method = "GET")
        return ContactLookup(
            peer = Person.from(result.getJSONObject("peer")),
            contact = result.optJSONObject("contact")?.let(HumanContact::from),
        )
    }

    fun requestContact(peerId: String, requestId: String) = contactCommand(
        path = "/v1/contacts/requests",
        method = "POST",
        body = JSONObject().put("id", requestId).put("peer_id", peerId),
    )

    fun acceptContact(requestId: String) = contactCommand(
        path = "/v1/contacts/requests/$requestId/accept",
        method = "POST",
        body = JSONObject(),
    )

    fun changeContact(contact: HumanContact, change: ContactChange, remark: String) = contactCommand(
        path = "/v1/contacts/${contact.id}",
        method = "PATCH",
        body = JSONObject().put("action", change.name.lowercase())
            .put("friendship_id", contact.friendshipId).put("remark", remark),
    )

    private fun contactCommand(path: String, method: String, body: JSONObject) {
        val session = checkNotNull(accounts.session)
        local.saveRevisionedEntity(session, "contact", accounts.command(path, method, body))
        accounts.pullAfterWrite()
    }

    fun flushOutbox() {
        val session = accounts.session ?: return
        for (message in local.outbox(session).filter { it.status == "pending" }) {
            val confirmed =
                try {
                    accounts.command(
                        path = "/v1/conversations/${message.conversationId}/messages",
                        method = "POST",
                        body =
                            message.links.applyTo(
                                JSONObject().put("id", message.id).put("text", message.text)
                                    .put("membership_id", message.membershipId ?: JSONObject.NULL)
                            ),
                    )
                } catch (error: ApiException) {
                    if (error.status == 401 || error.status in 500..599 ||
                        error.status in listOf(408, 425, 429)
                    ) throw error
                    local.outboxStatus(session, message.id, "failed")
                    continue
                }
            local.confirmSent(session, confirmed)
        }
    }
}
