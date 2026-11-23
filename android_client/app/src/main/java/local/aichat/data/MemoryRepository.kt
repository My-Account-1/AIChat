package local.aichat.data

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** 记忆页按需读取原文和命中，消息同步保持原有游标。 */
internal class MemoryRepository(private val accounts: AccountRepository) {
    suspend fun page(
        roleId: String,
        query: String,
        keyword: Boolean,
        before: Long?,
        conversationId: String?,
        start: Instant?,
        end: Instant?,
    ): MemoryPageData {
        val result =
            accounts.command(
                path = "/v1/roles/$roleId/memory/search",
                method = "POST",
                body =
                    JSONObject()
                        .put("query", query)
                        .put("mode", if (keyword) "keyword" else "semantic")
                        .put("conversation_id", conversationId ?: JSONObject.NULL)
                        .put("before", before ?: JSONObject.NULL)
                        .put("start", start?.toString() ?: JSONObject.NULL)
                        .put("end", end?.toString() ?: JSONObject.NULL)
                        .put("limit", if (query.isBlank() || keyword) 30 else 8),
            )
        if (query.isBlank() || keyword) {
            return MemoryPageData(
                records = records(result.getJSONArray("records")),
                nextBefore = if (result.isNull("next_before")) null else result.getLong("next_before"),
                semanticStatus = result.optionalString("semantic_status"),
            )
        }
        if (result.optBoolean("keyword_fallback") || result.optionalString("semantic_status") == "keyword_only") {
            return page(roleId, query, true, before, conversationId, start, end).copy(
                keywordFallback = true,
                queryError = result.optionalString("query_error"),
            )
        }
        val hits = result.getJSONArray("hits")
        val found =
            (0 until hits.length()).map { index ->
                val hit = hits.getJSONObject(index)
                records(hit.getJSONArray("records")).first { it.id == hit.getString("anchor_id") }
            }
        return MemoryPageData(
            records = found,
            semanticStatus = result.optionalString("semantic_status"),
            queryError = result.optionalString("query_error"),
        )
    }

    suspend fun nearby(roleId: String, messageId: String, conversationId: String?): List<MemoryRecord> =
        records(
            accounts
                .command(
                    "/v1/roles/$roleId/memory/$messageId/nearby" +
                        conversationId?.let { "?conversation_id=$it" }.orEmpty(),
                    "GET",
                )
                .getJSONArray("records")
        )

    suspend fun sources(roleId: String): List<MemorySource> {
        val values =
            accounts.command("/v1/roles/$roleId/memory/sources", "GET").getJSONArray("sources")
        return (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            MemorySource(
                id = value.getString("id"),
                title = value.getString("title"),
                kind = value.getString("source"),
                state = value.getString("state"),
                crossAllowed = value.getBoolean("cross_allowed"),
            )
        }
    }

    suspend fun setAccess(roleId: String, sourceId: String, allowed: Boolean) {
        val session = accounts.current()
        accounts.command(
            session = session, path = "/v1/roles/$roleId/memory/sources/$sourceId", method = "PUT",
            body = JSONObject().put("cross_allowed", allowed),
        )
        accounts.pullAfterWrite(session)
    }

    private fun records(values: JSONArray): List<MemoryRecord> =
        (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            MemoryRecord(
                id = value.getString("id"),
                senderName = value.getString("sender_name"),
                time = value.getString("created_at"),
                text = value.getString("text"),
                excerpt = value.optionalString("excerpt"),
                revoked = value.optBoolean("sender_revoked"),
                transcriptSource = value.optJSONObject("asset")?.optString("media_source")
                    ?.takeIf { it.startsWith("stt:") }?.removePrefix("stt:"),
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
    val transcriptSource: String? = null,
)

/** 已退出的群仍保留可查询的历史。 */
data class MemorySource(
    val id: String, val title: String, val kind: String, val state: String, val crossAllowed: Boolean,
) {
    val conversationId: String? get() = id.takeUnless { kind == "private_chat" }
    val isGroup get() = kind == "group_chat" || kind == "shared_chat"
}

data class MemoryPageData(
    val records: List<MemoryRecord>, val nextBefore: Long? = null, val semanticStatus: String? = null,
    val queryError: String? = null, val keywordFallback: Boolean = false,
)
