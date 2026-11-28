package local.aichat.data

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTableLockedException
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Tag

data class MessageWindow(
    val messages: List<ChatMessage>,
    val older: Boolean,
    val newer: Boolean,
    val latestSeq: Long,
    val confirmed: Boolean = true,
) {
    /** 实时投影可以更新现有行，跨窗口的位置由服务端分页确认。 */
    fun withCurrentRows(live: List<ChatMessage>, access: HistoryAccess): List<ChatMessage> {
        val current = live.associateBy(ChatMessage::id)
        return messages.filter { access.allows(it.seq) }.map { current[it.id] ?: it }
    }

    fun extend(page: MessageWindow, towardNewer: Boolean): MessageWindow =
        if (towardNewer) page.copy(
            messages = mergeMessageRows(messages, page.messages), older = older, confirmed = confirmed,
        ) else copy(messages = mergeMessageRows(page.messages, messages), older = page.older)
}

data class MessageSearch(val messages: List<ChatMessage>, val nextBefore: Long?)

/** 一次读取采用页面所见的快照和会话资格。 */
internal data class HistoryReadScope(
    val account: AccountScope,
    val snapshot: Long,
    val ranges: Map<String, HistoryAccess>,
)

/** 历史窗口与共享群头像的纯离线缓存仅对容量满或锁争用降级。 */
internal fun SQLiteException.isTransientCacheWriteFailure(): Boolean =
    this is SQLiteFullException ||
        this is SQLiteDatabaseLockedException ||
        this is SQLiteTableLockedException

/** 会话范围在请求期间变化，页面应等待新的投影。 */
internal class HistoryChanged : IOException("会话历史已更新，请重新加载")

private fun JSONObject.historyMessages(): List<ChatMessage> {
    val rows = getJSONArray("messages")
    return (0 until rows.length()).map { ChatMessage.from(rows.getJSONObject(it)) }
}

/** 历史、搜索与现有同步缓存沿用同一份消息正文，直到同步和缓存共用新的消息类型。 */
private inline fun <reified T> T.legacyMessagePage() = JSONObject(wireJson.encodeToString(this))

internal interface ConversationReadHttp {
    @GET("v1/conversations/{conversationId}/messages")
    suspend fun history(
        @Tag proof: SignedHttpRequest,
        @Path("conversationId") conversationId: String,
        @Query("limit") limit: Int,
        @Query("before") before: Long?,
        @Query("after") after: Long?,
        @Query("anchor_id") anchor: String?,
    ): Response<ConversationHistoryPage>

    @GET("v1/conversations/search")
    suspend fun searchVisible(
        @Tag proof: SignedHttpRequest,
        @Query("query") query: String,
        @Query("before") before: Long?,
    ): Response<ConversationSearchPage>

    @GET("v1/conversations/{conversationId}/messages/search")
    suspend fun searchConversation(
        @Tag proof: SignedHttpRequest,
        @Path("conversationId") conversationId: String,
        @Query("query") query: String,
        @Query("before") before: Long?,
    ): Response<ConversationSearchPage>
}

/** 服务端给出历史窗口及其两侧和最新消息的位置。 */
@Serializable
internal data class ConversationHistoryPage(
    val messages: List<JsonObject>,
    @SerialName("has_older") val older: Boolean,
    @SerialName("has_newer") val newer: Boolean,
    @SerialName("latest_seq") val latestSeq: Long,
)

/** 两种搜索范围使用同一种向前翻页位置。 */
@Serializable
internal data class ConversationSearchPage(
    val messages: List<JsonObject>,
    @SerialName("next_before") val nextBefore: Long? = null,
)

/** 按会话授权读取带游标的历史窗口和搜索结果。 */
internal class ChatHistory(
    private val accounts: AccountRepository,
    private val projection: ChatProjection,
) {
    private val local = accounts.local

    /** 可读范围和本机记录来自同一个事务视图。 */
    private fun <T> read(scope: HistoryReadScope, id: String?, load: (Session) -> T): T {
        val session = scope.account.session
        accounts.requireCurrent(session)
        val result = local.readProjection {
            requireHistory(scope, id)
            load(session)
        }
        accounts.requireCurrent(session)
        return result
    }

    private fun requireHistory(scope: HistoryReadScope, id: String?) {
        val session = scope.account.session
        if (local.snapshotVersion(session) != scope.snapshot) throw HistoryChanged()
        val ranges = projection.read(session).historyAccess
        val current = if (id == null) ranges else ranges.filterKeys { it == id }
        if (current != scope.ranges || (id != null && id !in current)) throw HistoryChanged()
    }

    /** 只有当前历史窗口能为首次已读投递取得数据基线。 */
    fun readReceiptScope(scope: HistoryReadScope, id: String): ProjectionScope =
        accounts.commit(scope.account.session) {
            read(scope, id) { session -> accounts.projectionScope(session) }
        }

    /** 已读回执在投递基线内合入时，仍须对应当前可读范围。 */
    fun confirmRead(scope: HistoryReadScope, id: String, receipt: JSONObject): Unit = local.readProjection {
        val session = scope.account.session
        val range = scope.ranges.getValue(id)
        if (projection.read(session).historyAccess[id] == range && range.allows(receipt.getLong("read_seq"))) {
            local.confirmRead(session, receipt, range.generation)
        }
    }

    suspend fun cachedSearch(
        scope: HistoryReadScope, id: String?, query: String, before: Long?,
    ): MessageSearch {
        val context = currentCoroutineContext()
        return read(scope, id) { session ->
            val limit = 40
            val matches = local.messages.search(
                session = session,
                id = id,
                scopes = scope.ranges,
                term = query.searchFold(),
                before = before ?: Long.MAX_VALUE,
                limit = limit + 1,
                context = context,
            )
            val rows = matches.take(limit)
            MessageSearch(messages = rows, nextBefore = if (matches.size > limit) rows.last().seq else null)
        }
    }

    fun cachedHead(scope: HistoryReadScope, id: String, anchor: String?): MessageWindow? =
        read(scope, id) { session -> cachedWindows(session, id, scope.ranges.getValue(id)) }.let { windows ->
            if (anchor == null) windows.maxWithOrNull(compareBy<MessageWindow> { it.messages.last().seq }.thenBy { it.confirmed })
            else windows.filter { window -> window.messages.any { it.id == anchor } }
                .maxWithOrNull(compareBy<MessageWindow> { it.confirmed }.thenBy { it.messages.size })
                ?: windows.maxByOrNull { it.messages.last().seq }
        }

    fun cachedWindow(scope: HistoryReadScope, id: String, edge: Long, newer: Boolean): MessageWindow? =
        read(scope, id) { session -> cachedWindows(session, id, scope.ranges.getValue(id)) }.asSequence().filter { window ->
            if (newer) window.messages.last().seq > edge else window.messages.first().seq < edge
        }.sortedWith(compareBy<MessageWindow> { window ->
            if (newer) window.messages.first { it.seq > edge }.seq
            else -window.messages.last { it.seq < edge }.seq
        }.thenByDescending { it.confirmed }).firstOrNull()

    private fun cachedWindows(session: Session, id: String, access: HistoryAccess): List<MessageWindow> {
        val pages = local.messages.windows(session, id, access.cutoff).sortedBy(CachedMessagePage::first)
        val recent = local.messages.recentRows(session, id, access.cutoff, limit = RecentMessageLimit)
        val tail = maxOf(pages.maxOfOrNull { it.latestSeq } ?: 0, recent.lastOrNull()?.getLong("seq") ?: 0)
        val groups = mutableListOf<List<CachedMessagePage>>()
        for (page in pages) {
            val group = groups.lastOrNull()
            if (group != null && group.any { previous ->
                previous.last >= page.first || page.key == "&after=${previous.last}" || previous.key == "&before=${page.first}"
            }) {
                groups[groups.lastIndex] = group + page
            } else {
                groups.add(listOf(page))
            }
        }
        val windows = groups.map { group ->
            val rows = group.flatMap { it.messages }.distinctBy(ChatMessage::id).sortedBy(ChatMessage::seq)
            val reachesStart = group.any { it.first == rows.first().seq && !it.older }
            MessageWindow(rows, older = !reachesStart, newer = rows.last().seq < tail, latestSeq = tail)
        }
        val spans = mutableListOf<MutableList<ChatMessage>>()
        var previousDelivery: Pair<Long, String?>? = null
        for (value in recent) {
            val seq = value.getLong("seq")
            val covered = windows.any { seq in it.messages.first().seq..it.messages.last().seq }
            val delivery = if (value.has("sync_snapshot") && value.has("delivery_membership_id")) {
                value.getLong("sync_snapshot") to value.optionalString("delivery_membership_id")
            } else null
            if (!covered) {
                val row = ChatMessage.from(value)
                if (delivery != null && delivery == previousDelivery) spans.last().add(row)
                else spans.add(mutableListOf(row))
            }
            previousDelivery = if (covered) null else delivery
        }
        return windows + spans.map { rows ->
            MessageWindow(rows, older = true, newer = rows.last().seq < tail, latestSeq = tail, confirmed = false)
        }
    }

    suspend fun history(
        scope: HistoryReadScope, id: String, before: Long?, after: Long?, anchor: String?,
    ): MessageWindow {
        val newerThan = after.takeIf { before == null }
        val anchorId = anchor.takeIf { before == null && after == null }
        val position = when {
            before != null -> "&before=$before"
            newerThan != null -> "&after=$newerThan"
            anchorId != null -> "&anchor_id=${Uri.encode(anchorId)}"
            else -> "head"
        }
        val session = read(scope, id) { it }
        val page = accounts.command(session = session, api = ConversationReadHttp::class.java) { proof ->
            history(
                proof = proof,
                conversationId = id,
                limit = 40,
                before = before,
                after = newerThan,
                anchor = anchorId,
            )
        }
        val cached = page.legacyMessagePage()
        val result = MessageWindow(
            messages = cached.historyMessages(),
            older = page.older,
            newer = page.newer,
            latestSeq = page.latestSeq,
        )
        val range = scope.ranges.getValue(id)
        if (!range.allows(result.latestSeq) || result.messages.any { !range.allows(it.seq) }) throw HistoryChanged()
        var verified = false
        try {
            accounts.commit(session) {
                local.readProjection {
                    requireHistory(scope, id)
                    verified = true
                    local.messages.saveWindow(
                        session = session,
                        conversation = id,
                        requestKey = position,
                        value = cached,
                    )
                }
            }
        } catch (error: SQLiteException) {
            if (!verified || !error.isTransientCacheWriteFailure()) throw error
        }
        return result
    }

    suspend fun search(scope: HistoryReadScope, id: String?, query: String, before: Long?): MessageSearch {
        val session = read(scope, id) { it }
        val page = accounts.command(session = session, api = ConversationReadHttp::class.java) { proof ->
            if (id == null) searchVisible(proof = proof, query = query, before = before)
            else searchConversation(proof = proof, conversationId = id, query = query, before = before)
        }
        return read(scope, id) {
            MessageSearch(
                messages = page.legacyMessagePage().historyMessages()
                    .filter { scope.ranges[it.conversationId]?.allows(it.seq) == true },
                nextBefore = page.nextBefore,
            )
        }
    }
}
