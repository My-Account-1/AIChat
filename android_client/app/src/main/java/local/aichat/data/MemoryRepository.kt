package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

/** 记忆页按需读取原文和命中，消息同步保持原有游标。 */
internal class MemoryRepository(private val accounts: AccountRepository) {
    fun browse(roleId: String, before: Long?, conversationId: String?): MemoryPageData {
        val query =
            listOfNotNull(
                before?.let { "before=$it" },
                conversationId?.let { "conversation_id=$it" },
            )
        val suffix = if (query.isEmpty()) "" else query.joinToString("&", prefix = "?")
        val page = accounts.command("/v1/roles/$roleId/memory$suffix", "GET")
        return MemoryPageData(
            records = records(page.getJSONArray("records")),
            nextBefore = if (page.isNull("next_before")) null else page.getLong("next_before"),
        )
    }

    fun search(roleId: String, query: String, conversationId: String?): MemoryPageData {
        val result =
            accounts.command(
                path = "/v1/roles/$roleId/memory/search",
                method = "POST",
                body =
                    JSONObject()
                        .put("query", query)
                        .put("conversation_id", conversationId ?: JSONObject.NULL),
            )
        val hits = result.getJSONArray("hits")
        val found =
            (0 until hits.length()).map { index ->
                val hit = hits.getJSONObject(index)
                records(hit.getJSONArray("records")).first { it.id == hit.getString("anchor_id") }
            }
        return MemoryPageData(records = found)
    }

    fun nearby(roleId: String, messageId: String, conversationId: String?): List<MemoryRecord> =
        records(
            accounts
                .command(
                    "/v1/roles/$roleId/memory/$messageId/nearby" +
                        conversationId?.let { "?conversation_id=$it" }.orEmpty(),
                    "GET",
                )
                .getJSONArray("records")
        )

    fun sources(roleId: String): List<MemorySource> {
        val values =
            accounts.command("/v1/roles/$roleId/memory/sources", "GET").getJSONArray("sources")
        return (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            MemorySource(
                value.getString("id"),
                value.getString("title"),
                value.getString("source") != "private_chat",
                value.getString("state") == "left",
            )
        }
    }

    private fun records(values: JSONArray): List<MemoryRecord> =
        (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            MemoryRecord(
                id = value.getString("id"),
                senderName = value.getString("sender_name"),
                time = value.getString("created_at"),
                text = value.getString("text"),
                excerpt = if (value.has("excerpt")) value.getString("excerpt") else null,
                revoked = value.optBoolean("sender_revoked"),
            )
        }
}

/** 搜索摘录与完整原文可共用来源 ID。 */
data class MemoryRecord(
    val id: String,
    val senderName: String,
    val time: String,
    val text: String,
    val excerpt: String?,
    val revoked: Boolean = false,
)

data class MemorySource(val id: String, val title: String, val separate: Boolean, val left: Boolean)

data class MemoryPageData(val records: List<MemoryRecord>, val nextBefore: Long? = null)
