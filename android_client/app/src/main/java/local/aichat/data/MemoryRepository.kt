package local.aichat.data

import java.io.IOException
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** 一次记忆查询沿用页面的账号、数据快照和角色记忆修订。 */
internal data class MemoryReadScope(
    val account: AccountScope,
    val snapshot: Long,
    val roleId: String,
    val revision: Long,
)

internal class MemoryChanged : IOException("记忆范围已变化，请重新加载")

/** 记忆页按需读取原文和命中，消息同步保持原有游标。 */
internal class MemoryRepository(private val accounts: AccountRepository) {
    private val local = accounts.local

    private fun requireScope(scope: MemoryReadScope) {
        val session = scope.account.session
        accounts.requireCurrent(session)
        local.readProjection {
            if (local.snapshotVersion(session) != scope.snapshot) throw ProjectionChanged()
            val revision = local.entity(session, "memory", scope.roleId)?.getLong("revision") ?: 0
            if (revision != scope.revision) throw MemoryChanged()
        }
        accounts.requireCurrent(session)
    }

    private suspend fun read(
        scope: MemoryReadScope,
        suffix: String,
        method: String,
        body: JSONObject? = null,
    ): JSONObject {
        requireScope(scope)
        val reply = accounts.command(
            session = scope.account.session,
            path = "/v1/roles/${scope.roleId}/memory$suffix",
            method = method,
            body = body,
        )
        requireScope(scope)
        return reply
    }

    suspend fun page(
        scope: MemoryReadScope,
        query: String,
        keyword: Boolean,
        before: Long?,
        conversationId: String?,
        start: Instant?,
        end: Instant?,
    ): MemoryPageData {
        val normalized = query.normalizeMemoryQuery()
        val result =
            read(
                scope = scope,
                suffix = "/search",
                method = "POST",
                body =
                    JSONObject()
                        .put("query", normalized)
                        .put("mode", if (keyword) "keyword" else "semantic")
                        .put("conversation_id", conversationId ?: JSONObject.NULL)
                        .put("before", before ?: JSONObject.NULL)
                        .put("start", start?.toString() ?: JSONObject.NULL)
                        .put("end", end?.toString() ?: JSONObject.NULL)
                        .put("limit", if (normalized.isEmpty() || keyword) 30 else 8),
            )
        // 按响应结构分发，服务端将空查询或折叠空白查询转交分页时直接解析 records。
        val pageRecords = result.optJSONArray("records")
        if (pageRecords != null) {
            return MemoryPageData(
                records = records(pageRecords),
                nextBefore = if (result.isNull("next_before")) null else result.getLong("next_before"),
                semanticStatus = result.optionalString("semantic_status"),
                queryError = result.optionalString("query_error"),
            )
        }
        if (result.optBoolean("keyword_fallback") || result.optionalString("semantic_status") == "keyword_only") {
            return page(
                scope = scope,
                query = normalized,
                keyword = true,
                before = before,
                conversationId = conversationId,
                start = start,
                end = end,
            ).copy(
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

    suspend fun nearby(scope: MemoryReadScope, messageId: String, conversationId: String?): List<MemoryRecord> =
        records(
            read(
                scope = scope,
                suffix = "/$messageId/nearby" + conversationId?.let { "?conversation_id=$it" }.orEmpty(),
                method = "GET",
            ).getJSONArray("records")
        )

    suspend fun sources(scope: MemoryReadScope): List<MemorySource> {
        val values = read(scope = scope, suffix = "/sources", method = "GET").getJSONArray("sources")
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

    suspend fun setAccess(scope: MemoryReadScope, sourceId: String, allowed: Boolean) {
        val session = scope.account.session
        requireScope(scope)
        accounts.command(
            session = session, path = "/v1/roles/${scope.roleId}/memory/sources/$sourceId", method = "PUT",
            body = JSONObject().put("cross_allowed", allowed),
        )
        accounts.pullAfterWrite(session)
        accounts.requireCurrent(session)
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
