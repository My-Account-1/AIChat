package local.aichat.data

import org.json.JSONObject

/** 名称配置与用户备注分离，联系停用保留私聊入口。 */
data class Friend(
    val id: String,
    val conversationId: String,
    val config: JSONObject,
    val remark: String,
    val state: String,
    val addedAt: String,
) {
    val nickname: String
        get() = config.getString("nickname")

    val displayName: String
        get() = remark.ifBlank { nickname }

    val avatar: String?
        get() = if (config.isNull("avatar")) null else config.getString("avatar")

    companion object {
        fun from(value: JSONObject) =
            Friend(
                id = value.getString("id"),
                conversationId = value.getString("conversation_id"),
                config = value.getJSONObject("config"),
                remark = value.getString("remark"),
                state = value.getString("state"),
                addedAt = value.getString("added_at"),
            )
    }
}

data class ChatSummary(
    val id: String,
    val roleId: String,
    val state: String,
    val unread: Int,
    val readSeq: Long,
    val lastSeq: Long,
    val lastText: String,
    val lastAt: String,
    val replyError: String?,
) {
    companion object {
        fun from(value: JSONObject) =
            ChatSummary(
                id = value.getString("id"),
                roleId = value.getString("role_id"),
                state = value.getString("state"),
                unread = value.getInt("unread"),
                readSeq = value.getLong("read_seq"),
                lastSeq = value.getLong("last_seq"),
                lastText = value.getString("last_text"),
                lastAt = value.getString("last_at"),
                replyError =
                    if (value.isNull("reply_error")) null else value.getString("reply_error"),
            )
    }
}

data class ChatMessage(
    val id: String,
    val conversationId: String,
    val seq: Long,
    val senderKind: String,
    val senderName: String,
    val text: String,
    val createdAt: String,
    val status: String = "sent",
) {
    companion object {
        fun from(value: JSONObject) =
            ChatMessage(
                id = value.getString("id"),
                conversationId = value.getString("conversation_id"),
                seq = value.getLong("seq"),
                senderKind = value.getString("sender_kind"),
                senderName = value.getString("sender_name"),
                text = value.getString("text"),
                createdAt = value.getString("created_at"),
            )
    }
}

data class CharacterPreset(val id: String, val config: JSONObject)

/** 服务端投影与本地草稿、待发送记录分别读取。 */
data class ChatData(
    val friends: List<Friend> = emptyList(),
    val conversations: List<ChatSummary> = emptyList(),
    val messages: List<ChatMessage> = emptyList(),
    val presets: List<CharacterPreset> = emptyList(),
    val drafts: Map<String, String> = emptyMap(),
    val outbox: List<ChatMessage> = emptyList(),
    val defaults: JSONObject = JSONObject(),
    val catalog: JSONObject = JSONObject(),
)
