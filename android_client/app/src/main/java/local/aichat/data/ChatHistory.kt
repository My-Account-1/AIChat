package local.aichat.data

import android.net.Uri
import org.json.JSONArray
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
    fun cachedSearch(id: String?, scopes: Map<String, HistoryAccess>): List<ChatMessage> {
        val session = accounts.session ?: return emptyList()
        return accounts.local.historyWindows(session, id).flatMap { (conversation, value) ->
            val access = scopes[conversation]
            if (access == null) emptyList()
            else cachedPages(value, access).flatMap { it.historyMessages() }.filter { access.allows(it.seq) }
        }
    }

    fun cachedHead(id: String, access: HistoryAccess, anchor: String?): MessageWindow? {
        val session = accounts.session ?: return null
        val pages = cachedPages(accounts.local.entity(session, "chat_window", id), access)
        val recent = accounts.local.recentMessages(session, id, access.cutoff)
        fun recentWindow(rows: List<ChatMessage>): MessageWindow? = rows.lastOrNull()?.let {
            MessageWindow(messages = rows, older = true, newer = false, latestSeq = it.seq, confirmed = false)
        }
        if (anchor != null) {
            pages.firstOrNull { it.historyMessages().any { row -> row.id == anchor } }?.let {
                return MessageWindow.from(it)
            }
            if (recent.any { it.id == anchor }) return recentWindow(recent)
        }
        val head = pages.firstOrNull { it.optBoolean("head") }?.let(MessageWindow::from)
        if (head == null) return recentWindow(recent)
        if (recent.any { it.seq > head.latestSeq }) {
            return recentWindow(mergeMessageRows(head.messages, recent))
        }
        return head
    }

    private fun cachedPages(value: JSONObject?, access: HistoryAccess): List<JSONObject> {
        if (value?.optString("history_scope") != access.cacheKey) return emptyList()
        val pages = value.getJSONArray("pages")
        return (0 until pages.length()).map(pages::getJSONObject)
    }

    suspend fun history(id: String, access: HistoryAccess, before: Long?, after: Long?, anchor: String?): MessageWindow {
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
        val result = MessageWindow.from(value)
        accounts.commit(session) {
            val head = position.isEmpty()
            val key = position.ifEmpty { "head" }
            val existing = cachedPages(accounts.local.entity(session, "chat_window", id), access)
                .filterNot { it.getString("key") == key }
            val saved = listOf(value.put("key", key).put("head", head)) + existing
            val pages = saved.filter { it.getBoolean("head") } + saved.filterNot { it.getBoolean("head") }.take(7)
            accounts.local.saveEntity(
                session, "chat_window", id,
                JSONObject().put("history_scope", access.cacheKey).put("pages", JSONArray(pages)),
            )
        }
        return result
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
