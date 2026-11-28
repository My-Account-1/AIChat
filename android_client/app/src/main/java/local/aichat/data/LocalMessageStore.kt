package local.aichat.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** 一页的请求边界和当前可读消息，正文由统一缓存提供。 */
internal data class CachedMessagePage(
    val key: String,
    val messages: List<ChatMessage>,
    val older: Boolean,
    val latestSeq: Long,
) {
    val first get() = messages.first().seq
    val last get() = messages.last().seq
}

internal const val RecentMessageLimit = 160

/** 每条消息只保存一份，实时记录和已访问历史页分别决定其留存。 */
internal class LocalMessageStore(private val store: LocalStore) {
    private val accountWhere = "server_id = ? AND account_id = ?"
    private val conversationWhere = "$accountWhere AND conversation_id = ?"
    private val messageWhere = "$accountWhere AND kind = 'message'"
    private val timelineWhere = "$conversationWhere AND kind = 'message' AND in_timeline = 1"

    private fun account(session: Session) = arrayOf(session.serverId, session.accountId)
    private fun conversation(session: Session, id: String) = account(session) + id

    fun createTables(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE chat_history_windows(
               window_id INTEGER PRIMARY KEY AUTOINCREMENT,
               server_id TEXT NOT NULL, account_id TEXT NOT NULL, conversation_id TEXT NOT NULL,
               request_key TEXT NOT NULL, has_older INTEGER NOT NULL,
               latest_seq INTEGER NOT NULL,
               UNIQUE(server_id, account_id, conversation_id, request_key))""",
        )
        db.execSQL(
            """CREATE TABLE chat_history_items(
               window_id INTEGER NOT NULL, message_id TEXT NOT NULL,
               PRIMARY KEY(window_id, message_id))""",
        )
        db.execSQL("CREATE INDEX history_item_messages ON chat_history_items(message_id, window_id)")
        db.execSQL(
            """CREATE INDEX conversation_messages
               ON entities(server_id, account_id, conversation_id, message_seq DESC)
               WHERE kind = 'message'""",
        )
        db.execSQL(
            """CREATE INDEX account_messages ON entities(server_id, account_id, message_seq DESC)
               WHERE kind = 'message'""",
        )
    }

    /** 历史页只填入缺失正文，页和引用随同调用方的账号事务更新。 */
    fun saveWindow(session: Session, conversation: String, requestKey: String, value: JSONObject) {
        val db = store.writableDatabase
        val args = conversation(session, conversation)
        deleteWindows("$conversationWhere AND request_key = ?", args + requestKey)
        val window = db.insert(
            "chat_history_windows",
            SQLiteDatabase.CONFLICT_NONE,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("conversation_id", conversation)
                put("request_key", requestKey)
                put("has_older", value.getBoolean("has_older"))
                put("latest_seq", value.getLong("latest_seq"))
            },
        )
        val messages = value.getJSONArray("messages")
        for (i in 0 until messages.length()) {
            val row = messages.getJSONObject(i)
            saveMessage(session, row, recent = false)
            db.insert(
                "chat_history_items",
                SQLiteDatabase.CONFLICT_NONE,
                ContentValues().apply {
                    put("window_id", window)
                    put("message_id", row.getString("id"))
                },
            )
        }
        deleteWindows(
            """window_id IN (SELECT window_id FROM chat_history_windows WHERE $conversationWhere
               AND request_key != 'head' ORDER BY window_id DESC LIMIT -1 OFFSET 7)""",
            args,
        )
        deleteUnreferenced(session, conversation)
    }

    private data class WindowMark(val key: String, val older: Boolean, val latest: Long)

    fun windows(session: Session, id: String, cutoff: Long?): List<CachedMessagePage> =
        store.readableDatabase.query(
            """SELECT w.request_key, w.has_older, w.latest_seq, m.payload
               FROM chat_history_windows w JOIN chat_history_items i ON i.window_id = w.window_id
               JOIN entities m ON m.server_id = w.server_id AND m.account_id = w.account_id
                 AND m.kind = 'message' AND m.id = i.message_id
               WHERE w.server_id = ? AND w.account_id = ? AND w.conversation_id = ?
                 AND m.message_seq <= ?
               ORDER BY w.window_id DESC, m.message_seq""",
            conversation(session, id) + (cutoff ?: Long.MAX_VALUE).toString(),
        ).use { cursor ->
            val windows = linkedMapOf<WindowMark, MutableList<ChatMessage>>()
            while (cursor.moveToNext()) {
                val mark = WindowMark(
                    key = cursor.getString(0),
                    older = cursor.getInt(1) == 1,
                    latest = minOf(cursor.getLong(2), cutoff ?: Long.MAX_VALUE),
                )
                windows.getOrPut(mark, ::mutableListOf).add(ChatMessage.from(JSONObject(cursor.getString(3))))
            }
            windows.map { (mark, rows) ->
                CachedMessagePage(
                    key = mark.key,
                    messages = rows,
                    older = mark.older,
                    latestSeq = mark.latest,
                )
            }
        }

    fun changedTimelines(session: Session, after: Long, through: Long): List<String> =
        store.readableDatabase.query(
            """SELECT DISTINCT conversation_id FROM entities WHERE $messageWhere
               AND in_timeline = 1 AND revision > ? AND revision <= ?""",
            account(session) + arrayOf(after.toString(), through.toString()),
        ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }

    fun recentRows(session: Session, id: String, cutoff: Long?, limit: Int): List<JSONObject> =
        store.readableDatabase.query(
            """SELECT payload FROM entities WHERE $timelineWhere AND message_seq <= ?
               ORDER BY message_seq DESC LIMIT ?""",
            conversation(session, id) + arrayOf((cutoff ?: Long.MAX_VALUE).toString(), limit.toString()),
        ).use { rows ->
            buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0))) }.asReversed()
        }

    /** 同时搜索已访问页与实时消息，以可读截止位过滤后读取匹配字段。 */
    fun search(
        session: Session,
        id: String?,
        scopes: Map<String, HistoryAccess>,
        term: String,
        before: Long,
        limit: Int,
        context: CoroutineContext,
    ): List<ChatMessage> {
        val scope = if (id == null) "" else " AND conversation_id = ?"
        val args = account(session) + listOfNotNull(before.toString(), id)
        return store.readableDatabase.query(
            """SELECT conversation_id, message_seq, payload FROM entities
               WHERE $messageWhere AND message_seq < ?$scope ORDER BY message_seq DESC""",
            args,
        ).use { rows ->
            buildList {
                while (size < limit && rows.moveToNext()) {
                    context.ensureActive()
                    if (scopes[rows.getString(0)]?.allows(rows.getLong(1)) == true) {
                        val payload = rows.getString(2)
                        if (cachedTextMatches(payload, term)) add(ChatMessage.from(JSONObject(payload)))
                    }
                }
            }
        }
    }

    /** 先由历史看到的消息收到发送回执后，也要纳入实时记录。 */
    fun confirmSent(session: Session, message: JSONObject) {
        val existing = store.readableDatabase.query(
            "SELECT in_timeline, payload FROM entities WHERE $messageWhere AND id = ?",
            account(session) + message.getString("id"),
        ).use { row ->
            if (!row.moveToFirst()) null
            else {
                if (row.getInt(0) == 1) return
                JSONObject(row.getString(1))
            }
        }
        retainDelivery(message, existing)
        saveMessage(session, message, recent = true)
    }

    /** 同步或快照补读刷新正文，已有的投递代次用于维持窗口连续性。 */
    fun applySynced(session: Session, message: JSONObject) {
        if (!message.has("delivery_membership_id")) {
            retainDelivery(message, store.entity(session, "message", message.getString("id")))
        }
        saveMessage(session, message, recent = true)
    }

    private fun retainDelivery(message: JSONObject, existing: JSONObject?) {
        if (existing != null && existing.has("sync_snapshot") && existing.has("delivery_membership_id")) {
            message.put("sync_snapshot", existing.getLong("sync_snapshot"))
            message.put("delivery_membership_id", existing.get("delivery_membership_id"))
        }
    }

    private fun saveMessage(session: Session, message: JSONObject, recent: Boolean) {
        store.writableDatabase.insert(
            "entities",
            if (recent) SQLiteDatabase.CONFLICT_REPLACE else SQLiteDatabase.CONFLICT_IGNORE,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("kind", "message")
                put("id", message.getString("id"))
                put("payload", message.toString())
                put("conversation_id", message.getString("conversation_id"))
                put("message_seq", message.getLong("seq"))
                put("in_timeline", recent)
            },
        )
    }

    /** 先释放实时留存，再回收两种来源都已释放的消息。 */
    fun trimTimeline(session: Session, id: String) {
        val args = conversation(session, id)
        store.writableDatabase.execSQL(
            """UPDATE entities SET in_timeline = 0
               WHERE $timelineWhere AND message_seq < (
                 SELECT message_seq FROM entities WHERE $timelineWhere
                 ORDER BY message_seq DESC LIMIT 1 OFFSET ${RecentMessageLimit - 1}
               )""",
            args + args,
        )
        deleteUnreferenced(session, id)
    }

    private fun deleteUnreferenced(session: Session, id: String) {
        store.writableDatabase.execSQL(
            """DELETE FROM entities WHERE $conversationWhere AND kind = 'message' AND in_timeline = 0
               AND NOT EXISTS (
                 SELECT 1 FROM chat_history_items i JOIN chat_history_windows w ON i.window_id = w.window_id
                 WHERE i.message_id = entities.id AND w.server_id = entities.server_id
                   AND w.account_id = entities.account_id AND w.conversation_id = entities.conversation_id
               )""",
            conversation(session, id),
        )
    }

    private fun deleteWindows(where: String, args: Array<String>) {
        val db = store.writableDatabase
        db.execSQL(
            """DELETE FROM chat_history_items WHERE window_id IN (
               SELECT window_id FROM chat_history_windows WHERE $where)""",
            args,
        )
        db.delete("chat_history_windows", where, args)
    }

    /** 游标回退时历史页与账号正文一起重新建立。 */
    fun clearWindows(session: Session) = deleteWindows(accountWhere, account(session))

    /** 快照只保留仍有会话入口的缓存。 */
    fun retainVisible(session: Session) {
        val args = account(session) + account(session)
        val absent = """conversation_id NOT IN (
            SELECT id FROM entities WHERE $accountWhere AND kind = 'conversation' AND payload IS NOT NULL
        )"""
        deleteWindows("$accountWhere AND $absent", args)
        store.writableDatabase.delete("entities", "$messageWhere AND $absent", args)
    }
}
