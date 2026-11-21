package local.aichat.data

import android.net.Uri
import org.json.JSONObject

data class MessageWindow(
    val messages: List<ChatMessage>,
    val older: Boolean,
    val newer: Boolean,
    val latestSeq: Long,
    val confirmed: Boolean = true,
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

data class MessageSearch(val messages: List<ChatMessage>, val nextBefore: Long?)

private fun JSONObject.historyMessages(): List<ChatMessage> {
    val rows = getJSONArray("messages")
    return (0 until rows.length()).map { ChatMessage.from(rows.getJSONObject(it)) }
}

/** 按会话授权读取带游标的历史窗口和搜索结果。 */
internal class ChatHistory(private val accounts: AccountRepository) {
    fun cachedSearch(id: String?, scopes: Map<String, String>): List<ChatMessage> {
        val session = accounts.session ?: return emptyList()
        return accounts.local.historyWindows(session, id).flatMap { (conversation, value) ->
            if (value.optString("history_scope") == scopes[conversation]) value.historyMessages() else emptyList()
        }
    }

    fun cachedHead(id: String, scope: String, anchor: String?, cutoff: Long?): MessageWindow? {
        val session = accounts.session ?: return null
        fun cached(kind: String) = accounts.local.entity(session, kind, id)
            ?.takeIf { it.optString("history_scope") == scope }?.let(MessageWindow::from)
        if (anchor != null) {
            val window = cached("chat_window")
            if (window?.messages?.any { it.id == anchor } == true) return window
        }
        cached("chat_head")?.let { return it }
        val recent = accounts.local.recentMessages(session, id, cutoff)
        return recent.lastOrNull()?.let {
            MessageWindow(messages = recent, older = true, newer = false, latestSeq = it.seq, confirmed = false)
        }
    }

    suspend fun history(id: String, scope: String, before: Long?, after: Long?, anchor: String?): MessageWindow {
        val position = when {
            before != null -> "&before=$before"
            after != null -> "&after=$after"
            anchor != null -> "&anchor_id=${Uri.encode(anchor)}"
            else -> ""
        }
        val session = accounts.current()
        val value = accounts.command(
            session = session, path = "/v1/conversations/$id/messages?limit=40$position", method = "GET",
        )
        if (position.isEmpty()) {
            accounts.local.saveEntity(session, "chat_head", id, JSONObject(value.toString()).put("history_scope", scope))
        }
        accounts.local.saveEntity(session, "chat_window", id, value.put("history_scope", scope))
        return MessageWindow.from(value)
    }

    suspend fun search(id: String?, query: String, before: Long?): MessageSearch {
        val position = before?.let { "&before=$it" }.orEmpty()
        val path = if (id == null) "/v1/conversations/search" else "/v1/conversations/$id/messages/search"
        val value = accounts.command(
            path = "$path?query=${Uri.encode(query)}$position", method = "GET",
        )
        return MessageSearch(
            messages = value.historyMessages(),
            nextBefore = if (value.isNull("next_before")) null else value.getLong("next_before"),
        )
    }
}
