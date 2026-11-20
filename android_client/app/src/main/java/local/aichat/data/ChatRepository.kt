package local.aichat.data

import android.net.Uri
import android.os.SystemClock
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import org.json.JSONObject

/** 聊天指令与离线待发送事实在账号连接之上协作。 */
class ChatRepository(private val accounts: AccountRepository) {
    private val projection = ChatProjection(accounts.local)
    private val local
        get() = accounts.local
    private data class Backoff(val failures: Int, val until: Long)
    private val backoff = mutableMapOf<String, Backoff>()
    private var outboxSession: Session? = null

    fun cached(session: Session? = accounts.session): ChatData = projection.read(session)

    internal fun syncDefaults(session: Session) {
        val value = accounts.command(session = session, path = "/v1/defaults", method = "GET")
        local.saveEntity(session, "defaults", session.accountId, value)
        val limits = accounts.command(session = session, path = "/v1/activity-limits", method = "GET")
        local.saveEntity(session, "activity_limits", session.accountId, limits)
    }

    fun command(path: String, method: String, body: JSONObject? = null): JSONObject {
        val session = accounts.current()
        val result = accounts.command(session, path, method, body)
        accounts.pullAfterWrite(session)
        return result
    }

    /** 创建回执先落入本地投影，打开新资料页时可以直接读取。 */
    fun create(path: String, kind: String, body: JSONObject): JSONObject {
        val session = accounts.current()
        val result = accounts.command(session = session, path = path, method = "POST", body = body)
        local.saveEntity(session, kind, result.getString("id"), result)
        accounts.pullAfterWrite(session)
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
        val session = accounts.current()
        local.saveRevisionedEntity(session, "contact", accounts.command(session, path, method, body))
        accounts.pullAfterWrite(session)
    }

    /** 单个会话按顺序发送，暂时拒绝只推迟该会话的队首。 */
    @Synchronized
    fun flushOutbox(session: Session): Long? {
        if (outboxSession !== session) {
            backoff.clear()
            outboxSession = session
        }
        val pending = local.outbox(session).filter { it.status == "pending" }
        backoff.keys.retainAll(pending.mapTo(hashSetOf(), ChatMessage::conversationId))
        for (message in pending) {
            val conversation = message.conversationId
            val prior = backoff[conversation]
            if (prior != null && prior.until > SystemClock.elapsedRealtime()) continue
            val confirmed =
                try {
                    accounts.command(
                        session = session,
                        path = "/v1/conversations/$conversation/messages",
                        method = "POST",
                        body =
                            message.links.applyTo(
                                JSONObject().put("id", message.id).put("text", message.text)
                                    .put("membership_id", message.membershipId ?: JSONObject.NULL)
                            ),
                    )
                } catch (error: IOException) {
                    if (error is SessionChanged || error is ConnectException || error is UnknownHostException ||
                        error is ApiException && (error.status == 401 || error.status in 502..504)
                    ) throw error
                    if (error is ApiException && error.status !in 500..599 && error.status !in listOf(408, 425, 429)) {
                        backoff.remove(conversation)
                        local.outboxStatus(session, message.id, "failed")
                    } else {
                        val failures = ((prior?.failures ?: 0) + 1).coerceAtMost(5)
                        val delay = (1000L shl failures).coerceAtMost(30_000L)
                        backoff[conversation] = Backoff(failures, SystemClock.elapsedRealtime() + delay)
                    }
                    continue
                }
            backoff.remove(conversation)
            local.confirmSent(session, confirmed)
        }
        return backoff.values.minOfOrNull { (it.until - SystemClock.elapsedRealtime()).coerceAtLeast(1) }
    }
}
