package local.aichat.data

import java.io.IOException
import org.json.JSONObject

/** 聊天指令与离线待发送事实在账号连接之上协作。 */
class ChatRepository(private val accounts: AccountRepository) {
    private val local
        get() = accounts.local

    fun cached(session: Session? = accounts.session): ChatData {
        if (session == null) return ChatData()
        return ChatData(
            friends = local.entities(session, "role").map(Friend::from),
            conversations = local.entities(session, "conversation").map(ChatSummary::from),
            messages =
                local.entities(session, "message").map(ChatMessage::from).sortedBy { it.seq },
            presets =
                local.entities(session, "preset").map {
                    CharacterPreset(it.getString("id"), it.getJSONObject("config"))
                },
            drafts = local.drafts(session),
            outbox = local.outbox(session),
            defaults = local.entities(session, "defaults").firstOrNull() ?: JSONObject(),
            activityLimits = local.entities(session, "activity_limits").firstOrNull() ?: JSONObject(),
            catalog = local.cache(session).catalog ?: JSONObject(),
            groups = local.entities(session, "group").map(GroupInfo::from),
            stickers = local.entities(session, "sticker").map(MediaAsset::from),
            moments = local.entities(session, "moment").map(MomentPost::from).sortedByDescending { it.seq },
        )
    }

    fun syncDefaults() {
        val session = accounts.session ?: return
        val value = accounts.command(path = "/v1/defaults", method = "GET")
        local.saveEntity(session, "defaults", session.accountId, value)
        val limits = accounts.command(path = "/v1/activity-limits", method = "GET")
        local.saveEntity(session, "activity_limits", session.accountId, limits)
    }

    fun command(path: String, method: String, body: JSONObject? = null): JSONObject {
        val result = accounts.command(path, method, body)
        accounts.pullEvents()
        return result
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
                            ),
                    )
                } catch (error: IOException) {
                    local.outboxStatus(session, message.id, "failed")
                    throw error
                }
            local.confirmSent(session, confirmed)
        }
    }
}
