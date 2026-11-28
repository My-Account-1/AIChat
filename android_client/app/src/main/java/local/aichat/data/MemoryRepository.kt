package local.aichat.data

import java.io.IOException
import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Tag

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

    private suspend fun <T : Any> read(
        scope: MemoryReadScope,
        request: suspend MemoryHttp.(SignedHttpRequest) -> Response<T>,
    ): T {
        requireScope(scope)
        val reply = accounts.command(
            session = scope.account.session,
            api = MemoryHttp::class.java,
            request = request,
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
        val result = read(scope) { proof ->
            search(
                proof = proof,
                roleId = scope.roleId,
                search = MemorySearchRequest(
                    query = normalized,
                    mode = if (keyword) MemorySearchMode.Keyword else MemorySearchMode.Semantic,
                    conversationId = conversationId,
                    before = before,
                    start = start?.toString(),
                    end = end?.toString(),
                    limit = if (normalized.isEmpty() || keyword) 30 else 8,
                ),
            )
        }
        val pageRecords = result.records
        if (pageRecords != null) {
            return MemoryPageData(
                records = pageRecords.map { it.record() },
                nextBefore = result.nextBefore,
                semanticStatus = result.semanticStatus,
                queryError = result.queryError,
                keywordFallback = result.keywordFallback,
            )
        }
        val hits = result.hits ?: throw IOException("服务器响应格式不正确")
        return MemoryPageData(
            records = hits.map { hit -> hit.records.first { it.id == hit.anchorId }.record() },
            semanticStatus = result.semanticStatus,
            queryError = result.queryError,
        )
    }

    suspend fun nearby(scope: MemoryReadScope, messageId: String, conversationId: String?): List<MemoryRecord> =
        read(scope) { proof ->
            nearby(
                proof = proof,
                roleId = scope.roleId,
                messageId = messageId,
                conversationId = conversationId,
            )
        }.records.map { it.record() }

    suspend fun sources(scope: MemoryReadScope): List<MemorySource> =
        read(scope) { proof -> sources(proof = proof, roleId = scope.roleId) }.sources

    suspend fun setAccess(scope: MemoryReadScope, sourceId: String, allowed: Boolean) {
        val session = scope.account.session
        requireScope(scope)
        accounts.command(session = session, api = MemoryHttp::class.java) { proof ->
            setAccess(
                proof = proof,
                roleId = scope.roleId,
                sourceId = sourceId,
                access = MemoryAccessRequest(crossAllowed = allowed),
            )
        }
        accounts.pullAfterWrite(session)
        accounts.requireCurrent(session)
    }
}

/** Android 通过这组接口浏览和调整由服务器保存的记忆。 */
internal interface MemoryHttp {
    @POST("v1/roles/{roleId}/memory/search")
    suspend fun search(
        @Tag proof: SignedHttpRequest,
        @Path("roleId") roleId: String,
        @Body search: MemorySearchRequest,
    ): Response<MemorySearchResponse>

    @GET("v1/roles/{roleId}/memory/{messageId}/nearby")
    suspend fun nearby(
        @Tag proof: SignedHttpRequest,
        @Path("roleId") roleId: String,
        @Path("messageId") messageId: String,
        @Query("conversation_id") conversationId: String?,
    ): Response<MemoryRecordsResponse>

    @GET("v1/roles/{roleId}/memory/sources")
    suspend fun sources(
        @Tag proof: SignedHttpRequest,
        @Path("roleId") roleId: String,
    ): Response<MemorySourcesResponse>

    @PUT("v1/roles/{roleId}/memory/sources/{sourceId}")
    suspend fun setAccess(
        @Tag proof: SignedHttpRequest,
        @Path("roleId") roleId: String,
        @Path("sourceId") sourceId: String,
        @Body access: MemoryAccessRequest,
    ): Response<MemorySource>
}

@Serializable
internal enum class MemorySearchMode {
    @SerialName("semantic") Semantic,
    @SerialName("keyword") Keyword,
}

/** 相同查询条件用于浏览、关键词分页及语义搜索。 */
@Serializable
internal data class MemorySearchRequest(
    val query: String,
    val mode: MemorySearchMode,
    @SerialName("conversation_id") val conversationId: String?,
    val before: Long?,
    val start: String?,
    val end: String?,
    val limit: Int,
)

/** 浏览和关键词分页返回记录，语义搜索返回以原消息为锚点的命中。 */
@Serializable
internal data class MemorySearchResponse(
    val records: List<MemoryRecordPayload>? = null,
    val hits: List<MemorySearchHit>? = null,
    @SerialName("next_before") val nextBefore: Long? = null,
    @SerialName("semantic_status") val semanticStatus: String? = null,
    @SerialName("query_error") val queryError: String? = null,
    @SerialName("keyword_fallback") val keywordFallback: Boolean = false,
)

/** 命中以锚点标识选择包含上下文的记录中的一条。 */
@Serializable
internal data class MemorySearchHit(
    @SerialName("anchor_id") val anchorId: String,
    val records: List<MemoryRecordPayload>,
)

/** 定位返回锚点及其附近可读取的记录。 */
@Serializable
internal data class MemoryRecordsResponse(val records: List<MemoryRecordPayload>)

/** 来源列表由服务端汇总访问状态及跨会话使用设置。 */
@Serializable
internal data class MemorySourcesResponse(val sources: List<MemorySource>)

/** 跨会话使用设置随来源保存。 */
@Serializable
internal data class MemoryAccessRequest(@SerialName("cross_allowed") val crossAllowed: Boolean)

/** 记忆页面从附件元数据识别正文里的语音转写。 */
@Serializable
internal data class MemoryAssetPayload(@SerialName("media_source") val mediaSource: String? = null)

/** 记忆记录携带原文，语音转写来源从附件投影中提取。 */
@Serializable
internal data class MemoryRecordPayload(
    val id: String,
    @SerialName("sender_name") val senderName: String,
    @SerialName("created_at") val time: String,
    val text: String,
    val excerpt: String? = null,
    @SerialName("sender_revoked") val revoked: Boolean = false,
    val asset: MemoryAssetPayload? = null,
) {
    fun record() = MemoryRecord(
        id = id,
        senderName = senderName,
        time = time,
        text = text,
        excerpt = excerpt,
        revoked = revoked,
        transcriptSource = asset?.mediaSource?.takeIf { it.startsWith("stt:") }?.removePrefix("stt:"),
    )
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
@Serializable
data class MemorySource(
    val id: String,
    val title: String,
    @SerialName("source") val kind: String,
    val state: String,
    @SerialName("cross_allowed") val crossAllowed: Boolean,
) {
    val conversationId: String? get() = id.takeUnless { kind == "private_chat" }
    val isGroup get() = kind == "group_chat" || kind == "shared_chat"
}

data class MemoryPageData(
    val records: List<MemoryRecord>, val nextBefore: Long? = null, val semanticStatus: String? = null,
    val queryError: String? = null, val keywordFallback: Boolean = false,
)
