package local.aichat.data

import android.database.sqlite.SQLiteException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** 朋友圈的本地读取和网络分页由朋友圈页面单独观察。 */
internal class MomentBrowse(private val accounts: AccountRepository) {
    private val local = accounts.local
    private val feed = local.momentFeed

    fun observeFeed(session: Session, snapshot: Long) = observe(session, snapshot) { feed.read(session) }

    fun observeComments(session: Session, snapshot: Long, id: String) =
        observe(session, snapshot) { feed.readComments(session, id) }

    fun observeLikers(session: Session, snapshot: Long, id: String) =
        observe(session, snapshot) { feed.readLikers(session, id) }

    fun observeComment(session: Session, snapshot: Long, post: String, id: String, reply: String?) =
        observe(session, snapshot) { feed.confirmedComment(session, post, id, reply) }

    private fun <T> observe(session: Session, snapshot: Long, read: () -> T) =
        accounts.momentChanges.map {
            try {
                requireSnapshot(session, snapshot)
                val value = read()
                requireSnapshot(session, snapshot)
                Result.success(value)
            } catch (error: IOException) {
                Result.failure(error)
            } catch (error: SQLiteException) {
                Result.failure(error)
            } catch (error: JSONException) {
                Result.failure(error)
            }
        }.flowOn(Dispatchers.IO)

    suspend fun loadPage(session: Session, snapshot: Long, before: Long?) = withContext(Dispatchers.IO) {
        val scope = accounts.projectionScope(session)
        val suffix = before?.let { "?before=$it" }.orEmpty()
        loadCurrent(scope = scope, snapshot = snapshot, path = "/v1/moments$suffix") { value ->
            feed.savePage(session = session, before = before, value = value)
        }
    }

    suspend fun refreshPost(session: Session, snapshot: Long, postId: String, mark: Long) = withContext(Dispatchers.IO) {
        val scope = accounts.projectionScope(session)
        try {
            loadCurrent(scope = scope, snapshot = snapshot, path = "/v1/moments/$postId") { value ->
                feed.saveDetail(session = session, id = postId, expected = mark, value = value)
            }
        } catch (error: ApiException) {
            if (error.code != "moment_not_visible") throw error
            accounts.commitProjection(scope) {
                requireSnapshot(session, snapshot)
                feed.finishHiddenRefresh(session, postId, mark)
                accounts.momentFeedChanged()
            }
        }
    }

    suspend fun loadComments(session: Session, snapshot: Long, postId: String, after: Long?) =
        loadDiscussion(session, snapshot, postId) { scope, access ->
            val suffix = after?.let { "?after=$it" }.orEmpty()
            loadCurrent(
                scope = scope,
                snapshot = snapshot,
                path = "/v1/moments/$postId/comments$suffix",
                alignReadPoint = after != null,
            ) { feed.saveComments(session = session, id = postId, access = access, after = after, value = it) }
        }

    suspend fun loadLikers(session: Session, snapshot: Long, postId: String, after: String?) =
        loadDiscussion(session, snapshot, postId) { scope, access ->
            var next = after
            repeat(3) {
                val suffix = next?.let { "?after=$it" }.orEmpty()
                var applied = MomentFeedStore.LikePageResult.Retry
                accounts.projectionCommand(scope = scope, path = "/v1/moments/$postId/likes$suffix", method = "GET") {
                    requireSnapshot(session, snapshot)
                    applied = feed.saveLikers(session = session, id = postId, access = access, after = next, value = it)
                    if (applied != MomentFeedStore.LikePageResult.Retry) accounts.momentFeedChanged()
                }
                when (applied) {
                    MomentFeedStore.LikePageResult.Applied -> return@loadDiscussion
                    MomentFeedStore.LikePageResult.Restart -> next = null
                    MomentFeedStore.LikePageResult.Retry -> Unit
                }
            }
            throw IOException("点赞有更新，请重试")
        }

    /** 评论和点赞请求同时核对快照与该帖可见性，旧页面不会补回已收回的内容。 */
    private suspend fun loadDiscussion(
        session: Session,
        snapshot: Long,
        postId: String,
        load: suspend (ProjectionScope, Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val scope = accounts.projectionScope(session)
        val access = accounts.commitProjection(scope) {
            requireSnapshot(session, snapshot)
            feed.accessCursor(session, postId)
        } ?: return@withContext
        try {
            load(scope, access)
        } catch (error: ApiException) {
            if (error.code != "moment_not_visible") throw error
            accounts.commitProjection(scope) {
                requireSnapshot(session, snapshot)
                feed.finishHiddenDiscussion(session, postId, access)
                accounts.momentFeedChanged()
            }
        }
    }

    private fun requireSnapshot(session: Session, expected: Long) {
        accounts.requireCurrent(session)
        if (local.snapshotVersion(session) != expected) throw ProjectionChanged()
    }

    /** 读取落后于已经合入的同步页时，从服务端的新读点重试。 */
    private suspend fun loadCurrent(
        scope: ProjectionScope,
        snapshot: Long,
        path: String,
        alignReadPoint: Boolean = false,
        apply: (JSONObject) -> Boolean,
    ) {
        fun applyAtSnapshot(value: JSONObject): Boolean {
            requireSnapshot(scope.session, snapshot)
            val applied = apply(value)
            if (applied) accounts.momentFeedChanged()
            return applied
        }

        repeat(3) {
            var catchUp = false
            var applied = false
            val value = accounts.projectionCommand(scope = scope, path = path, method = "GET") { page ->
                catchUp = alignReadPoint && page.getLong("cursor") > local.cursor(scope.session)
                if (!catchUp) applied = applyAtSnapshot(page)
            }
            if (catchUp) {
                // 先处理该读点前的权限变化，再拼接评论页。
                accounts.pullEvents(scope.session)
                applied = accounts.commitProjection(scope) {
                    value.getLong("cursor") <= local.cursor(scope.session) && applyAtSnapshot(value)
                }
            }
            if (applied) return
        }
        throw IOException("朋友圈有更新，请重试")
    }
}
