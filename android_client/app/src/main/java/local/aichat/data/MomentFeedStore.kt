package local.aichat.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** 已加载的动态和等待单帖补读的位置，由同一次本地投影读取。 */
data class MomentFeed(
    val posts: List<MomentPost> = emptyList(),
    val loaded: Boolean = false,
    val nextBefore: Long? = null,
    val refresh: Map<String, Long> = emptyMap(),
)

/** 界定已加载区间，并以读取或事件的同步位置为单帖合并依据。 */
internal class MomentFeedStore(private val store: LocalStore) {
    private fun account(session: Session) = arrayOf(session.serverId, session.accountId)

    fun createTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE moment_feed_windows(
               server_id TEXT NOT NULL, account_id TEXT NOT NULL,
               lower_seq INTEGER NOT NULL, before_seq INTEGER, sync_cursor INTEGER NOT NULL,
               PRIMARY KEY(server_id, account_id, lower_seq))""",
        )
    }

    fun reset(session: Session) {
        store.writableDatabase.delete("moment_feed_windows", "server_id = ? AND account_id = ?", account(session))
    }

    /** 空的最后一页也记录覆盖，让区间内先前不可见的旧帖可以随权限恢复。 */
    fun tail(session: Session): Long? = store.readableDatabase.rawQuery(
        """SELECT lower_seq FROM moment_feed_windows WHERE server_id = ? AND account_id = ?
           ORDER BY lower_seq LIMIT 1""",
        account(session),
    ).use { row -> if (row.moveToFirst()) row.getLong(0) else null }

    private fun coveringCursor(session: Session, postSeq: Long): Long? = store.readableDatabase.rawQuery(
        """SELECT sync_cursor FROM moment_feed_windows WHERE server_id = ? AND account_id = ?
           AND lower_seq <= ? AND (before_seq IS NULL OR before_seq > ?)""",
        account(session) + arrayOf(postSeq.toString(), postSeq.toString()),
    ).use { row -> if (row.moveToFirst()) row.getLong(0) else null }

    fun savePage(session: Session, before: Long?, value: JSONObject): Boolean = store.readProjection {
        if (tail(session) != before) return@readProjection true
        val cursor = value.getLong("cursor")
        if (cursor < store.cursor(session)) return@readProjection false
        val posts = value.getJSONArray("posts")
        for (index in 0 until posts.length()) {
            val post = posts.getJSONObject(index)
            val id = post.getString("id")
            store.momentEditor.applyPublication(session, post)
            savePost(session, id, cursor, post)
        }
        store.writableDatabase.insertOrThrow(
            "moment_feed_windows",
            null,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("lower_seq", if (value.isNull("next_before")) 0 else value.getLong("next_before"))
                put("before_seq", before)
                put("sync_cursor", cursor)
            },
        )
        true
    }

    fun refreshCursor(session: Session, id: String): Long? =
        store.entity(session, "moment_refresh", id)?.getLong("cursor")

    fun saveDetail(session: Session, id: String, expected: Long, value: JSONObject): Boolean = store.readProjection {
        if (refreshCursor(session, id) != expected) return@readProjection true
        val cursor = value.getLong("cursor")
        if (cursor < store.cursor(session)) return@readProjection false
        val post = value.getJSONObject("post")
        store.momentEditor.applyPublication(session, post)
        savePost(session, id, cursor, post)
        clearRefresh(session, id)
        true
    }

    fun finishHiddenRefresh(session: Session, id: String, expected: Long) {
        if (refreshCursor(session, id) == expected) clearRefresh(session, id)
    }

    private fun clearRefresh(session: Session, id: String) = store.saveEntity(session, "moment_refresh", id, null)

    /** 单页已包含该读点前的全部变更，随后补收的事件只应用更新的差量。 */
    fun applyEvent(session: Session, event: SyncItem) {
        val id = event.id
        val value = JSONObject(event.payload.toString())
        if (event.kind == SyncKind.MomentPublished) store.momentEditor.applyPublication(session, value)
        val current = store.entity(session, "moment", id)
        if (current != null && current.getLong("feed_cursor") >= event.seq) return
        when (event.kind) {
            SyncKind.MomentPublished -> {
                val covered = coveringCursor(session, value.getLong("seq")) ?: return
                if (event.seq > covered) savePost(session, id, event.seq, value)
            }
            SyncKind.MomentVisibility -> {
                val covered = coveringCursor(session, value.getLong("post_seq")) ?: return
                if (event.seq <= covered) return
                if (current != null) store.saveEntity(session, "moment", id, null)
                if (value.getBoolean("visible")) {
                    store.saveEntity(session, "moment_refresh", id, JSONObject().put("cursor", event.seq))
                } else if (refreshCursor(session, id) != null) {
                    clearRefresh(session, id)
                }
            }
            SyncKind.MomentLike -> if (current != null) {
                savePost(session, id, event.seq, applyLike(session, current, value))
            }
            SyncKind.MomentComment -> if (current != null) {
                savePost(session, id, event.seq, applyComment(current, value))
            }
            else -> error("非朋友圈事件")
        }
    }

    private fun savePost(session: Session, id: String, cursor: Long, value: JSONObject) =
        store.saveEntity(session, "moment", id, value.put("feed_cursor", cursor))

    private fun applyLike(session: Session, post: JSONObject, update: JSONObject): JSONObject {
        val author = update.getString("author_id")
        val liked = update.getBoolean("liked")
        val old = post.getJSONArray("likes")
        val likes = List(old.length(), old::getJSONObject).filter { it.getString("id") != author }.toMutableList()
        if (liked) likes.add(JSONObject().put("id", author).put("name", update.getString("author_name")))
        if (author == session.accountId) post.put("liked", liked)
        return post.put("likes", JSONArray(likes.sortedBy { it.getString("id") })).put("like_count", likes.size)
    }

    private fun applyComment(post: JSONObject, comment: JSONObject): JSONObject {
        val old = post.getJSONArray("comments")
        val id = comment.getString("id")
        val comments = List(old.length(), old::getJSONObject).filter { it.getString("id") != id } + comment
        return post.put("comments", JSONArray(comments.sortedBy { it.getLong("seq") }))
    }
}
