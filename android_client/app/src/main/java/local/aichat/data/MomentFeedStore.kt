package local.aichat.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 已加载的动态和等待单帖补读的标记，只含适合列表显示的内容。 */
data class MomentFeed(
    val posts: List<MomentPost> = emptyList(),
    val loaded: Boolean = false,
    val nextBefore: Long? = null,
    val refresh: Map<String, Long> = emptyMap(),
)

/** 已连续读取的评论前缀。 */
internal data class MomentDiscussion(
    val comments: List<MomentComment> = emptyList(),
    val loaded: Boolean = false,
    val nextAfter: Long? = null,
)

/** 在同一点赞版本下已读取的名单前缀。 */
internal data class MomentLikers(
    val people: List<MomentPerson> = emptyList(),
    val loaded: Boolean = false,
    val nextAfter: String? = null,
)

/** 朋友圈独立投影。帖子、评论与点赞各有读点，同步或单独读页均可更新。 */
internal class MomentFeedStore(private val store: LocalStore) {
    private val accountWhere = "server_id = ? AND account_id = ?"
    private val postWhere = "$accountWhere AND post_id = ?"

    private fun key(session: Session, id: String? = null): Array<String> {
        val account = arrayOf(session.serverId, session.accountId)
        return if (id == null) account else account + id
    }

    private fun values(session: Session, id: String? = null, fill: ContentValues.() -> Unit) =
        ContentValues().apply {
            put("server_id", session.serverId)
            put("account_id", session.accountId)
            if (id != null) put("post_id", id)
            fill()
        }

    fun createTable(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE moment_feed_windows(
               server_id TEXT NOT NULL, account_id TEXT NOT NULL,
               lower_seq INTEGER NOT NULL, before_seq INTEGER, sync_cursor INTEGER NOT NULL,
               PRIMARY KEY(server_id, account_id, lower_seq))""",
        )
        db.execSQL(
            """CREATE TABLE moment_posts(
               server_id TEXT NOT NULL, account_id TEXT NOT NULL, post_id TEXT NOT NULL,
               post_seq INTEGER NOT NULL, access_cursor INTEGER NOT NULL, payload TEXT,
               has_comments INTEGER NOT NULL DEFAULT 0,
               comments_cursor INTEGER, comments_after INTEGER,
               PRIMARY KEY(server_id, account_id, post_id))""",
        )
        db.execSQL(
            """CREATE TABLE moment_comments(
               server_id TEXT NOT NULL, account_id TEXT NOT NULL, post_id TEXT NOT NULL,
               comment_id TEXT NOT NULL, comment_seq INTEGER NOT NULL, payload TEXT NOT NULL,
               in_window INTEGER NOT NULL,
               PRIMARY KEY(server_id, account_id, post_id, comment_id))""",
        )
        db.execSQL(
            """CREATE INDEX moment_comments_order
               ON moment_comments(server_id, account_id, post_id, comment_seq)""",
        )
        db.execSQL(
            """CREATE TABLE moment_like_summary(
               server_id TEXT NOT NULL, account_id TEXT NOT NULL, post_id TEXT NOT NULL,
               liked INTEGER NOT NULL, total INTEGER NOT NULL, preview TEXT NOT NULL,
               like_cursor INTEGER NOT NULL, list_cursor INTEGER, list_after TEXT,
               PRIMARY KEY(server_id, account_id, post_id))""",
        )
        db.execSQL(
            """CREATE TABLE moment_likes(
               server_id TEXT NOT NULL, account_id TEXT NOT NULL, post_id TEXT NOT NULL,
               author_id TEXT NOT NULL, author_name TEXT NOT NULL,
               PRIMARY KEY(server_id, account_id, post_id, author_id))""",
        )
    }

    fun reset(session: Session) {
        for (table in listOf("moment_feed_windows", "moment_posts", "moment_comments", "moment_like_summary", "moment_likes")) {
            store.writableDatabase.delete(table, accountWhere, key(session))
        }
    }

    /** 空的最后一页也覆盖此前不可见的旧帖。 */
    fun tail(session: Session): Long? = store.readableDatabase.query(
        "SELECT MIN(lower_seq) FROM moment_feed_windows WHERE $accountWhere",
        key(session),
    ).use { row ->
        row.moveToFirst()
        if (row.isNull(0)) null else row.getLong(0)
    }

    private fun coveringCursor(session: Session, seq: Long): Long? = store.readableDatabase.query(
        """SELECT sync_cursor FROM moment_feed_windows WHERE $accountWhere
           AND lower_seq <= ? AND (before_seq IS NULL OR before_seq > ?)""",
        key(session) + arrayOf(seq.toString(), seq.toString()),
    ).use { row -> if (row.moveToFirst()) row.getLong(0) else null }

    private data class PostState(
        val cursor: Long,
        val visible: Boolean,
        val commentsCursor: Long?,
        val commentsAfter: Long?,
    )

    private fun postState(session: Session, id: String) = store.readableDatabase.query(
        "SELECT access_cursor, payload IS NOT NULL, comments_cursor, comments_after FROM moment_posts WHERE $postWhere",
        key(session, id),
    ).use { row ->
        if (row.moveToFirst()) PostState(
            cursor = row.getLong(0),
            visible = row.getInt(1) == 1,
            commentsCursor = if (row.isNull(2)) null else row.getLong(2),
            commentsAfter = if (row.isNull(3)) null else row.getLong(3),
        ) else null
    }

    fun accessCursor(session: Session, id: String): Long? =
        postState(session, id)?.takeIf { it.visible }?.cursor

    fun read(session: Session): MomentFeed = store.readProjection {
        val tail = tail(session)
        val posts = mutableListOf<MomentPost>()
        val refresh = mutableMapOf<String, Long>()
        store.readableDatabase.query(
            """SELECT p.post_id, p.access_cursor, p.payload, s.liked, s.total, s.preview, p.has_comments
               FROM moment_posts p LEFT JOIN moment_like_summary s USING(server_id, account_id, post_id)
               WHERE p.server_id = ? AND p.account_id = ? ORDER BY p.post_seq DESC""",
            key(session),
        ).use { rows ->
            while (rows.moveToNext()) {
                if (rows.isNull(2)) {
                    refresh[rows.getString(0)] = rows.getLong(1)
                } else {
                    posts.add(
                        MomentPost.from(
                            JSONObject(rows.getString(2))
                                .put("liked", rows.getInt(3) == 1)
                                .put("like_count", rows.getInt(4))
                                .put("likes", JSONArray(rows.getString(5)))
                                .put("has_comments", rows.getInt(6) == 1),
                        ),
                    )
                }
            }
        }
        MomentFeed(posts = posts, loaded = tail != null, nextBefore = tail?.takeIf { it > 0 }, refresh = refresh)
    }

    fun savePage(session: Session, before: Long?, value: JSONObject): Boolean = store.readProjection {
        if (tail(session) != before) return@readProjection true
        val cursor = value.getLong("cursor")
        if (cursor < store.cursor(session)) return@readProjection false
        val posts = value.getJSONArray("posts")
        for (index in 0 until posts.length()) {
            val post = posts.getJSONObject(index)
            store.momentEditor.applyPublication(session, post)
            savePost(session = session, value = post, cursor = cursor)
        }
        store.writableDatabase.insert(
            "moment_feed_windows",
            SQLiteDatabase.CONFLICT_NONE,
            values(session) {
                put("lower_seq", if (value.isNull("next_before")) 0 else value.getLong("next_before"))
                put("before_seq", before)
                put("sync_cursor", cursor)
            },
        )
        true
    }

    fun saveDetail(session: Session, id: String, expected: Long, value: JSONObject): Boolean = store.readProjection {
        if (!matchesRefresh(session, id, expected)) return@readProjection true
        val cursor = value.getLong("cursor")
        if (cursor < store.cursor(session)) return@readProjection false
        val post = value.getJSONObject("post")
        store.momentEditor.applyPublication(session, post)
        savePost(session = session, value = post, cursor = cursor)
        true
    }

    fun finishHiddenRefresh(session: Session, id: String, expected: Long): Unit = store.readProjection {
        if (matchesRefresh(session, id, expected)) removePost(session, id)
    }

    fun finishHiddenDiscussion(session: Session, id: String, access: Long?): Unit = store.readProjection {
        if (access != null && accessCursor(session, id) == access) removePost(session, id)
    }

    private fun matchesRefresh(session: Session, id: String, expected: Long) =
        postState(session, id)?.let { !it.visible && it.cursor == expected } == true

    private fun savePost(session: Session, value: JSONObject, cursor: Long) {
        val id = value.getString("id")
        val head = JSONObject(value.toString()).apply {
            for (field in listOf("has_comments", "liked", "like_count", "likes", "like_cursor")) remove(field)
        }
        store.writableDatabase.insert(
            "moment_posts",
            SQLiteDatabase.CONFLICT_REPLACE,
            values(session, id) {
                put("post_seq", head.getLong("seq"))
                put("access_cursor", cursor)
                put("payload", head.toString())
                put("has_comments", value.getBoolean("has_comments"))
            },
        )
        saveLikeSummary(session, id, value)
    }

    private fun removePost(session: Session, id: String) {
        for (table in listOf("moment_comments", "moment_likes", "moment_like_summary", "moment_posts")) {
            store.writableDatabase.delete(table, postWhere, key(session, id))
        }
    }

    /** 权限变化令旧帖子与已读讨论一起失效，随后由新读点填写。 */
    fun applyEvent(session: Session, event: SyncItem) {
        val id = event.id
        val value = JSONObject(event.payload.toString())
        val state = postState(session, id)
        when (event.kind) {
            SyncKind.MomentPublished -> {
                store.momentEditor.applyPublication(session, value)
                val covered = coveringCursor(session, value.getLong("seq")) ?: return
                if (state == null && event.seq > covered) savePost(session, value, event.seq)
            }
            SyncKind.MomentVisibility -> {
                val sequence = value.getLong("post_seq")
                val covered = coveringCursor(session, sequence) ?: return
                if (event.seq <= maxOf(covered, state?.cursor ?: 0L)) return
                removePost(session, id)
                if (value.getBoolean("visible")) {
                    store.writableDatabase.insert(
                        "moment_posts",
                        SQLiteDatabase.CONFLICT_NONE,
                        values(session, id) {
                            put("post_seq", sequence)
                            put("access_cursor", event.seq)
                        },
                    )
                }
            }
            SyncKind.MomentLike -> if (state?.visible == true && event.seq > state.cursor) {
                saveLikeSummary(session, id, value)
            }
            SyncKind.MomentComment -> if (state?.visible == true) {
                recordComment(session, id, state, event.seq, value)
            }
            else -> error("非朋友圈事件")
        }
    }

    /** 自己的同步回执可单独确认，列表只展示已经读到的连续前缀。 */
    private fun recordComment(
        session: Session, id: String, state: PostState, seq: Long, comment: JSONObject,
    ) {
        if (seq > state.cursor) {
            store.writableDatabase.execSQL(
                "UPDATE moment_posts SET has_comments = 1 WHERE $postWhere",
                key(session, id),
            )
        }
        val loaded = state.commentsCursor
        val append = loaded != null && state.commentsAfter == null && seq > loaded
        if (append || comment.getString("author_id") == session.accountId) {
            saveComment(session, id, comment, inWindow = append)
        }
    }

    fun readComments(session: Session, id: String): MomentDiscussion = store.readProjection {
        val state = postState(session, id) ?: return@readProjection MomentDiscussion()
        if (state.commentsCursor == null) return@readProjection MomentDiscussion()
        val rows = store.readableDatabase.query(
            "SELECT payload FROM moment_comments WHERE $postWhere AND in_window = 1 ORDER BY comment_seq",
            key(session, id),
        ).use { row ->
            buildList { while (row.moveToNext()) add(MomentComment.from(JSONObject(row.getString(0)))) }
        }
        MomentDiscussion(comments = rows, loaded = true, nextAfter = state.commentsAfter)
    }

    fun confirmedComment(session: Session, id: String, commentId: String, reply: String?): Boolean =
        store.readableDatabase.query(
            "SELECT payload FROM moment_comments WHERE $postWhere AND comment_id = ?",
            key(session, id) + commentId,
        ).use { row ->
            row.moveToFirst() && JSONObject(row.getString(0)).let {
                it.getString("author_id") == session.accountId && it.optionalString("reply_to_comment_id") == reply
            }
        }

    fun saveComments(
        session: Session,
        id: String,
        access: Long,
        after: Long?,
        value: JSONObject,
    ): Boolean = store.readProjection {
        val state = postState(session, id)
        if (state?.visible != true || state.cursor != access) return@readProjection true
        if (state.commentsAfter != after || (after == null && state.commentsCursor != null)) return@readProjection true
        val cursor = value.getLong("cursor")
        if (cursor < store.cursor(session)) return@readProjection false
        val rows = value.getJSONArray("comments")
        for (index in 0 until rows.length()) {
            saveComment(session, id, rows.getJSONObject(index), inWindow = true)
        }
        store.writableDatabase.update(
            "moment_posts",
            SQLiteDatabase.CONFLICT_NONE,
            ContentValues().apply {
                put("comments_cursor", cursor)
                if (value.isNull("next_after")) putNull("comments_after")
                else put("comments_after", value.getLong("next_after"))
            },
            postWhere,
            key(session, id),
        )
        true
    }

    private fun saveComment(session: Session, id: String, value: JSONObject, inWindow: Boolean) {
        store.writableDatabase.insert(
            "moment_comments",
            if (inWindow) SQLiteDatabase.CONFLICT_REPLACE else SQLiteDatabase.CONFLICT_IGNORE,
            values(session, id) {
                put("comment_id", value.getString("id"))
                put("comment_seq", value.getLong("seq"))
                put("payload", value.toString())
                put("in_window", inWindow)
            },
        )
    }

    private data class LikeState(val summaryCursor: Long, val listCursor: Long?, val listAfter: String?)

    private fun likeState(session: Session, id: String) = store.readableDatabase.query(
        "SELECT like_cursor, list_cursor, list_after FROM moment_like_summary WHERE $postWhere",
        key(session, id),
    ).use { row ->
        if (row.moveToFirst()) LikeState(
            summaryCursor = row.getLong(0),
            listCursor = if (row.isNull(1)) null else row.getLong(1),
            listAfter = row.getString(2),
        ) else null
    }

    /** 点赞回执只覆盖点赞摘要，不改变评论、帖子与账号同步的读点。 */
    fun applyLikeReceipt(session: Session, id: String, access: Long?, value: JSONObject): Unit = store.readProjection {
        if (access != null && accessCursor(session, id) == access) saveLikeSummary(session, id, value)
    }

    private fun saveLikeSummary(session: Session, id: String, value: JSONObject) {
        val cursor = value.getLong("like_cursor")
        val state = likeState(session, id)
        if (state != null && cursor <= state.summaryCursor) return
        val validList = state?.listCursor?.takeIf { it >= cursor }
        if (state?.listCursor != null && validList == null) {
            store.writableDatabase.delete("moment_likes", postWhere, key(session, id))
        }
        store.writableDatabase.insert(
            "moment_like_summary",
            SQLiteDatabase.CONFLICT_REPLACE,
            values(session, id) {
                put("liked", value.getBoolean("liked"))
                put("total", value.getInt("like_count"))
                put("preview", value.getJSONArray("likes").toString())
                put("like_cursor", cursor)
                put("list_cursor", validList)
                put("list_after", state?.listAfter?.takeIf { validList != null })
            },
        )
    }

    fun readLikers(session: Session, id: String): MomentLikers = store.readProjection {
        val state = likeState(session, id) ?: return@readProjection MomentLikers()
        if (state.listCursor == null) return@readProjection MomentLikers()
        val people = store.readableDatabase.query(
            "SELECT author_id, author_name FROM moment_likes WHERE $postWhere ORDER BY author_id",
            key(session, id),
        ).use { row ->
            buildList { while (row.moveToNext()) add(MomentPerson(row.getString(0), row.getString(1))) }
        }
        MomentLikers(people = people, loaded = true, nextAfter = state.listAfter)
    }

    enum class LikePageResult { Applied, Retry, Restart }

    fun saveLikers(
        session: Session,
        id: String,
        access: Long,
        after: String?,
        value: JSONObject,
    ): LikePageResult = store.readProjection {
        if (accessCursor(session, id) != access) return@readProjection LikePageResult.Applied
        val state = checkNotNull(likeState(session, id))
        if (state.listAfter != after || (after == null && state.listCursor != null)) return@readProjection LikePageResult.Applied
        val cursor = value.getLong("like_cursor")
        if (cursor < maxOf(state.summaryCursor, state.listCursor ?: 0)) return@readProjection LikePageResult.Retry
        if (after != null && cursor != state.listCursor) {
            store.writableDatabase.delete("moment_likes", postWhere, key(session, id))
            store.writableDatabase.execSQL(
                "UPDATE moment_like_summary SET list_cursor = NULL, list_after = NULL WHERE $postWhere",
                key(session, id),
            )
            return@readProjection LikePageResult.Restart
        }
        val people = value.getJSONArray("likes")
        for (index in 0 until people.length()) {
            val person = people.getJSONObject(index)
            store.writableDatabase.insert(
                "moment_likes",
                SQLiteDatabase.CONFLICT_REPLACE,
                values(session, id) {
                    put("author_id", person.getString("id"))
                    put("author_name", person.getString("name"))
                },
            )
        }
        store.writableDatabase.update(
            "moment_like_summary",
            SQLiteDatabase.CONFLICT_NONE,
            ContentValues().apply {
                put("list_cursor", cursor)
                put("list_after", value.optionalString("next_after"))
            },
            postWhere,
            key(session, id),
        )
        LikePageResult.Applied
    }
}
