package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

/** 记忆页按需读取原文和命中，消息同步保持原有游标。 */
internal class MemoryRepository(private val accounts: AccountRepository) {
    fun browse(roleId: String, before: Long?): MemoryPageData {
        val suffix = before?.let { "?before=$it" }.orEmpty()
        val page = accounts.command("/v1/roles/$roleId/memory$suffix", "GET")
        return MemoryPageData(
            records = records(page.getJSONArray("records")),
            nextBefore = if (page.isNull("next_before")) null else page.getLong("next_before"),
        )
    }

    fun search(roleId: String, query: String): MemoryPageData {
        val result =
            accounts.command(
                path = "/v1/roles/$roleId/memory/search",
                method = "POST",
                body = JSONObject().put("query", query),
            )
        val hits = result.getJSONArray("hits")
        val found =
            (0 until hits.length()).map { index ->
                val hit = hits.getJSONObject(index)
                records(hit.getJSONArray("records")).first { it.id == hit.getString("anchor_id") }
            }
        return MemoryPageData(records = found)
    }

    fun nearby(roleId: String, messageId: String): List<MemoryRecord> =
        records(
            accounts
                .command("/v1/roles/$roleId/memory/$messageId/nearby", "GET")
                .getJSONArray("records")
        )

    private fun records(values: JSONArray): List<MemoryRecord> =
        (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            MemoryRecord(
                id = value.getString("id"),
                senderName = value.getString("sender_name"),
                time = value.getString("created_at"),
                text = value.getString("text"),
                excerpt = if (value.has("excerpt")) value.getString("excerpt") else null,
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
)

data class MemoryPageData(val records: List<MemoryRecord>, val nextBefore: Long? = null)
