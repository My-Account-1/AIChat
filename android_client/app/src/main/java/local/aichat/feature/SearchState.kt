package local.aichat.feature

import android.database.sqlite.SQLiteException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import local.aichat.data.ChatMessage
import local.aichat.data.HistoryReadScope
import local.aichat.data.MessageSearch
import local.aichat.data.matchesText

/** 查询词、快照或会话范围变化时，原分页失效。 */
internal data class ChatSearchQuery(
    val text: String,
    val scope: HistoryReadScope,
)

/** 缓存和服务端各有分页进度，返回搜索页后仍沿用同一次查询。 */
internal class ChatSearchState {
    private var query: ChatSearchQuery? = null
    private var results = ChatSearchResults()

    fun resultsFor(request: ChatSearchQuery): ChatSearchResults {
        if (query != request) {
            query = request
            results = ChatSearchResults()
        }
        return results
    }
}

internal data class SearchRefreshPoint(val epoch: Long, val messages: Long)

internal class ChatSearchResults {
    val remote = SearchResultPages()
    val cached = SearchResultPages()
    var remotePoint by mutableStateOf<SearchRefreshPoint?>(null)
    var cachedPoint by mutableLongStateOf(-1)
    var messageChanges by mutableLongStateOf(0)
        private set

    private var lastTimelines: Map<String, List<ChatMessage>>? = null

    /** 正式消息的正文和附件名固定，检查新消息；实时窗口错开时补查可能越过的匹配。 */
    fun recordMessages(
        query: ChatSearchQuery,
        folded: String,
        timelines: Map<String, List<ChatMessage>>,
    ) {
        val previous = lastTimelines
        lastTimelines = timelines
        if (previous == null || previous === timelines) return
        for ((id, access) in query.scope.ranges) {
            val current = timelines[id].orEmpty()
            val last = previous[id].orEmpty()
            if (current === last || current.isEmpty()) continue

            val known = last.mapTo(hashSetOf(), ChatMessage::id)
            val visible = current.filter { access.allows(it.seq) }
            val skipped = visible.isNotEmpty() && (
                if (last.isEmpty()) visible.size > 1
                else visible.first().seq > last.last().seq
            )
            val appeared = visible.any { row -> row.id !in known && row.matchesText(folded) }
            if (skipped || appeared) {
                messageChanges++
                return
            }
        }
    }
}

internal enum class SearchFailure { Network, Storage }

/** 缺口从 before 向更早的结果读取，直到碰到曾读到的 lower 或列表末尾。 */
private data class SearchGap(val before: Long, val lower: Long?)

internal class SearchResultPages {
    var rows by mutableStateOf(emptyList<ChatMessage>())
        private set
    var nextBefore by mutableStateOf<Long?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var failure by mutableStateOf<SearchFailure?>(null)
        private set
    val failed: Boolean
        get() = failure != null
    var failedBefore by mutableStateOf<Long?>(null)
        private set

    private var gaps = emptyList<SearchGap>()
    private val gate = Mutex()

    /** 与现有分页共用一个入口，首屏补查也保留原先已经读到的区间。 */
    suspend fun load(
        before: Long?,
        waitForIdle: Boolean = false,
        canStart: () -> Boolean = { true },
        canCommit: () -> Boolean = { true },
        fetch: suspend (Long?) -> MessageSearch,
    ): Boolean {
        if (waitForIdle) {
            gate.lock()
        } else if (!gate.tryLock()) {
            return false
        }
        try {
            currentCoroutineContext().ensureActive()
            if (!canStart() || before != null && before != nextBefore) return false
            loading = true
            failure = null
            val page = fetch(before)
            currentCoroutineContext().ensureActive()
            if (!canCommit()) return false
            merge(before, page)
            loaded = true
            return true
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            if (!canCommit()) return false
            failedBefore = before
            failure = SearchFailure.Network
            return false
        } catch (_: SQLiteException) {
            currentCoroutineContext().ensureActive()
            if (!canCommit()) return false
            failedBefore = before
            failure = SearchFailure.Storage
            return false
        } finally {
            loading = false
            gate.unlock()
        }
    }

    private fun merge(before: Long?, page: MessageSearch) {
        val oldHead = rows.firstOrNull()?.seq
        val returnedThrough = page.nextBefore
        gaps = if (returnedThrough == null) {
            emptyList()
        } else {
            buildList {
                if (before == null && (oldHead == null || returnedThrough > oldHead)) {
                    add(SearchGap(before = returnedThrough, lower = oldHead))
                }
                for (gap in gaps) {
                    when {
                        returnedThrough >= gap.before -> add(gap)
                        gap.lower == null || returnedThrough > gap.lower ->
                            add(gap.copy(before = returnedThrough))
                    }
                }
            }
        }
        nextBefore = gaps.firstOrNull()?.before
        rows = (rows + page.messages).associateBy(ChatMessage::id).values.sortedByDescending(ChatMessage::seq)
    }
}
