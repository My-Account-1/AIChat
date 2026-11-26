package local.aichat.data

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTableLockedException
import android.net.Uri
import java.io.IOException
import java.util.TreeMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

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
        return read(scope, id) { session -> cachedSearch(session, id, scope.ranges, query, before, context) }
    }

    private fun cachedSearch(
        session: Session,
        id: String?,
        scopes: Map<String, HistoryAccess>,
        query: String,
        before: Long?,
        context: CoroutineContext,
    ): MessageSearch {
        val term = query.searchFold()
        val upper = before ?: Long.MAX_VALUE
        val limit = 40
        val matches = TreeMap<Long, ChatMessage>()
        accounts.local.searchTimeline(session, id, scopes, term, upper, limit + 1, context).forEach {
            matches[it.seq] = it
        }
        for ((conversation, value) in accounts.local.historyWindows(session, id)) {
            context.ensureActive()
            val access = scopes[conversation] ?: continue
            for (page in cachedPages(value)) {
                val rows = page.getJSONArray("messages")
                for (index in 0 until rows.length()) {
                    context.ensureActive()
                    val row = rows.getJSONObject(index)
                    val seq = row.getLong("seq")
                    if (seq >= upper || !access.allows(seq) || seq in matches) continue
                    if (matches.size > limit && seq < matches.firstKey()) continue
                    if (term !in row.getString("text").searchFold() &&
                        row.optJSONObject("asset")?.optString("name")?.searchFold()?.contains(term) != true
                    ) continue
                    matches[seq] = ChatMessage.from(row)
                    if (matches.size > limit + 1) matches.pollFirstEntry()
                }
            }
        }
        val messages = matches.descendingMap().values.take(limit)
        return MessageSearch(messages, if (matches.size > limit) messages.last().seq else null)
    }

    private data class CachedPage(val key: String, val window: MessageWindow) {
        val first get() = window.messages.first().seq
        val last get() = window.messages.last().seq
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
        val pages = cachedPages(accounts.local.entity(session, "chat_window", id)).mapNotNull { value ->
            val page = MessageWindow.from(value)
            val rows = page.messages.filter { access.allows(it.seq) }
            if (rows.isEmpty()) null else CachedPage(
                value.getString("key"),
                page.copy(messages = rows, latestSeq = minOf(page.latestSeq, access.cutoff ?: Long.MAX_VALUE)),
            )
        }.sortedBy(CachedPage::first)
        val recent = accounts.local.timelineRows(session, id, access.cutoff, limit = 160)
        val tail = maxOf(pages.maxOfOrNull { it.window.latestSeq } ?: 0, recent.lastOrNull()?.getLong("seq") ?: 0)
        val groups = mutableListOf<List<CachedPage>>()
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
            val rows = group.flatMap { it.window.messages }.distinctBy(ChatMessage::id).sortedBy(ChatMessage::seq)
            val reachesStart = group.any { it.first == rows.first().seq && !it.window.older }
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

    private fun cachedPages(value: JSONObject?): List<JSONObject> {
        if (value == null) return emptyList()
        val pages = value.getJSONArray("pages")
        return (0 until pages.length()).map(pages::getJSONObject)
    }

    suspend fun history(
        scope: HistoryReadScope, id: String, before: Long?, after: Long?, anchor: String?,
    ): MessageWindow {
        val position = when {
            before != null -> "&before=$before"
            after != null -> "&after=$after"
            anchor != null -> "&anchor_id=${Uri.encode(anchor)}"
            else -> ""
        }
        val session = read(scope, id) { it }
        val value = accounts.command(
            session = session, path = "/v1/conversations/$id/messages?limit=40$position", method = "GET",
        )
        val result = MessageWindow.from(value)
        val range = scope.ranges.getValue(id)
        if (!range.allows(result.latestSeq) || result.messages.any { !range.allows(it.seq) }) throw HistoryChanged()
        var verified = false
        try {
            accounts.commit(session) {
                local.readProjection {
                    requireHistory(scope, id)
                    verified = true
                    val head = position.isEmpty()
                    val key = position.ifEmpty { "head" }
                    val existing = cachedPages(local.entity(session, "chat_window", id))
                        .filterNot { it.getString("key") == key }
                    val saved = listOf(value.put("key", key).put("head", head)) + existing
                    val pages = saved.filter { it.getBoolean("head") } + saved.filterNot { it.getBoolean("head") }.take(7)
                    local.saveEntity(session, "chat_window", id, JSONObject().put("pages", JSONArray(pages)))
                }
            }
        } catch (error: SQLiteException) {
            if (!verified || !error.isTransientCacheWriteFailure()) throw error
        }
        return result
    }

    suspend fun search(scope: HistoryReadScope, id: String?, query: String, before: Long?): MessageSearch {
        val position = before?.let { "&before=$it" }.orEmpty()
        val path = if (id == null) "/v1/conversations/search" else "/v1/conversations/$id/messages/search"
        val value = accounts.command(
            session = read(scope, id) { it }, path = "$path?query=${Uri.encode(query)}$position", method = "GET",
        )
        return read(scope, id) {
            MessageSearch(
                messages = value.historyMessages().filter { scope.ranges[it.conversationId]?.allows(it.seq) == true },
                nextBefore = if (value.isNull("next_before")) null else value.getLong("next_before"),
            )
        }
    }
}
