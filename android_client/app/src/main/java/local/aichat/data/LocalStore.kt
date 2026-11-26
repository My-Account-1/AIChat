package local.aichat.data

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import java.io.IOException
import java.util.UUID
import java.util.WeakHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

private const val SchemaVersion = 1
private const val MomentPublicationKind = "local_moment_publication"
private const val LatestMomentPublicationId = "latest"
private const val MomentAttemptKind = "local_moment_attempt"
private const val ActiveMomentAttemptId = "active"

/** 本机连接指针持久化未获确认时抛出，由上层保留原运行态并提示重试。 */
internal class LocalPersistenceException(message: String) : IOException(message)

private data class ConnectionPointer(
    val address: String,
    val activeServer: String?,
    val activeAccount: String?,
)

private class ConnectionPointerState(initial: ConnectionPointer) {
    @Volatile
    var pointer: ConnectionPointer = initial
}

/** 缓存按服务器和账号分区，整页投影与游标原子提交。 */
class LocalStore(context: Context, databaseName: String = "aichat.db") :
    SQLiteOpenHelper(context, databaseName, null, SchemaVersion) {
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val pointerState = pointerStateFor(preferences)

    val deviceId: String =
        preferences.getString("device", null)
            ?: synchronized(pointerState) {
                preferences.getString("device", null)
                    ?: UUID.randomUUID().toString().also { id ->
                        applyPointer(
                            editor = preferences.edit().putString("device", id),
                            next = pointerState.pointer,
                        ).commit()
                    }
            }
    val address: String
        get() = pointerState.pointer.address

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE sessions(server_id TEXT, account_id TEXT, address TEXT NOT NULL,
               session_id TEXT NOT NULL, key_alias TEXT NOT NULL, used_at INTEGER NOT NULL,
               PRIMARY KEY(server_id, account_id))"""
        )
        db.execSQL(
            """CREATE TABLE accounts(server_id TEXT, account_id TEXT, profile TEXT, catalog TEXT,
               cursor INTEGER NOT NULL DEFAULT 0, snapshot INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(server_id, account_id))"""
        )
        db.execSQL(
            """CREATE TABLE entities(revision INTEGER PRIMARY KEY AUTOINCREMENT,
               server_id TEXT, account_id TEXT, kind TEXT, id TEXT, payload TEXT,
               conversation_id TEXT, message_seq INTEGER,
               UNIQUE(server_id, account_id, kind, id))"""
        )
        db.execSQL(
            "CREATE INDEX entity_revisions ON entities(server_id, account_id, revision)"
        )
        db.execSQL("CREATE INDEX recent_messages ON entities(server_id, account_id, conversation_id, message_seq DESC)")
        db.execSQL(
            """CREATE TABLE drafts(server_id TEXT, account_id TEXT, conversation_id TEXT,
               text TEXT NOT NULL, links TEXT NOT NULL, PRIMARY KEY(server_id, account_id, conversation_id))"""
        )
        db.execSQL(
            """CREATE TABLE outbox(server_id TEXT, account_id TEXT, id TEXT, conversation_id TEXT NOT NULL,
               text TEXT NOT NULL, links TEXT NOT NULL, created_at TEXT NOT NULL, status TEXT NOT NULL, membership_id TEXT,
               PRIMARY KEY(server_id, account_id, id))"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw SQLiteException(
            "本机数据库结构号为 $oldVersion，当前版本要求 $newVersion。请清除应用数据后重新登录",
        )
    }

    fun session(serverId: String, accountId: String? = null): Session? {
        val where = if (accountId == null) "server_id = ?" else "server_id = ? AND account_id = ?"
        val args = if (accountId == null) arrayOf(serverId) else arrayOf(serverId, accountId)
        readableDatabase.query("sessions", null, where, args, null, null, "used_at DESC", "1").use {
            if (!it.moveToFirst()) return null
            return Session(
                serverId = it.getString(it.getColumnIndexOrThrow("server_id")),
                accountId = it.getString(it.getColumnIndexOrThrow("account_id")),
                address = it.getString(it.getColumnIndexOrThrow("address")),
                id = it.getString(it.getColumnIndexOrThrow("session_id")),
                keyAlias = it.getString(it.getColumnIndexOrThrow("key_alias")),
            )
        }
    }

    private fun applyPointer(
        editor: SharedPreferences.Editor,
        next: ConnectionPointer,
    ): SharedPreferences.Editor {
        editor.putString("address", next.address)
        if (next.activeServer != null && next.activeAccount != null) {
            editor.putString("active_server", next.activeServer)
            editor.putString("active_account", next.activeAccount)
        } else {
            editor.remove("active_server").remove("active_account")
        }
        return editor
    }

    private fun writePointer(next: ConnectionPointer): Boolean =
        applyPointer(editor = preferences.edit(), next = next).commit()

    private inline fun updatePointer(
        onlyIfChanged: Boolean = false,
        transform: (ConnectionPointer) -> ConnectionPointer,
    ) {
        synchronized(pointerState) {
            val current = pointerState.pointer
            val next = transform(current)
            if (onlyIfChanged && next == current) return
            if (!writePointer(next)) {
                throw LocalPersistenceException("未能确认保存，请重试")
            }
            pointerState.pointer = next
        }
    }

    /** 成组提交目标服务器地址及活动会话指针，未获确认时不更新已确认快照。 */
    fun selectConnection(address: String, session: Session?) {
        updatePointer {
            ConnectionPointer(
                address = session?.address ?: address,
                activeServer = session?.serverId,
                activeAccount = session?.accountId,
            )
        }
    }

    fun saveSession(session: Session) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                "sessions",
                null,
                ContentValues().apply {
                    put("server_id", session.serverId)
                    put("account_id", session.accountId)
                    put("address", session.address)
                    put("session_id", session.id)
                    put("key_alias", session.keyAlias)
                    put("used_at", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            updatePointer {
                ConnectionPointer(
                    address = session.address,
                    activeServer = session.serverId,
                    activeAccount = session.accountId,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun activeSession(): Session? {
        val current = pointerState.pointer
        val server = current.activeServer ?: return null
        val account = current.activeAccount ?: return null
        return session(server, account)
    }

    companion object {
        private val pointerStates = WeakHashMap<SharedPreferences, ConnectionPointerState>()

        private fun pointerStateFor(preferences: SharedPreferences): ConnectionPointerState =
            synchronized(pointerStates) {
                pointerStates.getOrPut(preferences) {
                    ConnectionPointerState(readPointer(preferences))
                }
            }

        private fun readPointer(preferences: SharedPreferences): ConnectionPointer {
            val server = preferences.getString("active_server", null)
            val account = preferences.getString("active_account", null)
            val active = server != null && account != null
            return ConnectionPointer(
                address = preferences.getString("address", "") ?: "",
                activeServer = if (active) server else null,
                activeAccount = if (active) account else null,
            )
        }
    }

    /** 正式消息和待发送记录共享同一快照，发送确认前后各只显示一条。 */
    internal fun <T> readProjection(read: () -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val result = read()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    fun forget(session: Session) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "sessions",
                "server_id = ? AND account_id = ? AND session_id = ?",
                arrayOf(session.serverId, session.accountId, session.id),
            )
            // 仅当被遗忘会话仍为当前活跃指针时才清空，并在指针写入失败时回滚数据库删除。
            updatePointer(onlyIfChanged = true) { current ->
                if (current.activeServer == session.serverId && current.activeAccount == session.accountId) {
                    current.copy(activeServer = null, activeAccount = null)
                } else {
                    current
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        DeviceKeys.delete(session.keyAlias)
    }

    fun cache(session: Session): CachedAccount {
        readableDatabase
            .rawQuery(
                "SELECT profile, catalog, cursor FROM accounts WHERE server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            .use {
                if (!it.moveToFirst()) return CachedAccount(null, 0, null)
                return CachedAccount(
                    profile = it.getString(0)?.let { value -> Profile.from(JSONObject(value)) },
                    catalog = it.getString(1)?.let(::JSONObject),
                    cursor = it.getLong(2),
                )
            }
    }

    fun cursor(session: Session): Long =
        readableDatabase
            .rawQuery(
                "SELECT cursor FROM accounts WHERE server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }

    internal fun snapshotVersion(session: Session): Long =
        readableDatabase.rawQuery(
            "SELECT snapshot FROM accounts WHERE server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun saveCatalog(session: Session, catalog: JSONObject) {
        ensureAccount(session)
        writableDatabase.update(
            "accounts",
            ContentValues().apply { put("catalog", catalog.toString()) },
            "server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        )
    }

    /** 回执与同步都按同一资料版本更新，增量游标由整页同步维护。 */
    internal fun saveConfirmedProjection(
        session: Session,
        kind: SyncKind,
        value: JSONObject,
        replace: Boolean = false,
    ) {
        val id = value.getString("id")
        val isProfile = kind == SyncKind.Profile
        val account = arrayOf(session.serverId, session.accountId)
        val current = if (isProfile) {
            readableDatabase.rawQuery(
                "SELECT profile FROM accounts WHERE server_id = ? AND account_id = ?", account,
            ).use { row -> if (row.moveToFirst()) row.getString(0)?.let(::JSONObject) else null }
        } else {
            entity(session, kind.entity, id)
        }
        if (!replace && current != null) {
            val version = value.getLong("projection_seq")
            val previous = current.optLong("projection_seq")
            if (version < previous || (version == previous && (version > 0 || current.toString() == value.toString()))) return
        }
        if (isProfile) {
            ensureAccount(session)
            writableDatabase.update(
                "accounts",
                ContentValues().apply { put("profile", value.toString()) },
                "server_id = ? AND account_id = ?",
                account,
            )
        } else {
            saveEntity(session, kind.entity, id, value)
        }
    }

    private fun ensureAccount(session: Session) {
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO accounts(server_id, account_id) VALUES (?, ?)",
            arrayOf(session.serverId, session.accountId),
        )
    }

    fun saveEntity(session: Session, kind: String, id: String, value: JSONObject?) {
        writableDatabase.insertWithOnConflict(
            "entities",
            null,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("kind", kind)
                put("id", id)
                put("payload", value?.toString())
                if (kind == "message" && value != null) {
                    put("conversation_id", value.getString("conversation_id"))
                    put("message_seq", value.getLong("seq"))
                }
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    internal fun entity(session: Session, kind: String, id: String): JSONObject? =
        readableDatabase.rawQuery(
            "SELECT payload FROM entities WHERE server_id = ? AND account_id = ? AND kind = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, kind, id),
        ).use { row -> if (row.moveToFirst()) row.getString(0)?.let(::JSONObject) else null }

    internal fun momentPublication(session: Session, postId: String? = null): MomentPublication? =
        entity(session, MomentPublicationKind, postId ?: LatestMomentPublicationId)?.let { value ->
            MomentPublication(value.getString("post_id"), value.optionalString("draft_id"))
        }

    internal fun isMomentPublished(session: Session, postId: String): Boolean =
        entity(session, MomentPublicationKind, postId) != null

    internal fun isMomentDraftConsumed(session: Session, draftId: String): Boolean =
        readableDatabase.rawQuery(
            """SELECT payload FROM entities
               WHERE server_id = ? AND account_id = ? AND kind = ? AND id != ?""",
            arrayOf(
                session.serverId,
                session.accountId,
                MomentPublicationKind,
                LatestMomentPublicationId,
            ),
        ).use { rows ->
            while (rows.moveToNext()) {
                val payload = rows.getString(0)?.let(::JSONObject) ?: continue
                if (payload.optString("post_id") == draftId || payload.optionalString("draft_id") == draftId) {
                    return@use true
                }
            }
            false
        }

    private fun deleteEntity(session: Session, kind: String, id: String) {
        writableDatabase.delete(
            "entities",
            "server_id = ? AND account_id = ? AND kind = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, kind, id),
        )
    }

    private fun activeMomentAttemptId(session: Session): String? =
        entity(session, MomentAttemptKind, ActiveMomentAttemptId)
            ?.optString("post_id")
            ?.takeIf(String::isNotBlank)

    private fun deleteActiveAttemptIfMatches(session: Session, postId: String) {
        if (activeMomentAttemptId(session) == postId) {
            deleteEntity(session = session, kind = MomentAttemptKind, id = ActiveMomentAttemptId)
        }
    }

    internal fun momentAttempt(session: Session, postId: String): MomentAttempt? {
        if (postId == ActiveMomentAttemptId || isMomentPublished(session, postId)) return null
        return entity(session, MomentAttemptKind, postId)?.let(MomentAttempt::fromJson)
    }

    internal fun activeMomentAttempt(session: Session): MomentAttempt? {
        val postId = activeMomentAttemptId(session) ?: return null
        return momentAttempt(session, postId)
    }

    /** 发起 POST 前原子记录本账号单帖冻结尝试与当前编辑器绑定，顺带清理已确认帖子的残留记录。 */
    internal fun saveMomentAttempt(session: Session, attempt: MomentAttempt) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                """DELETE FROM entities
                   WHERE server_id = ? AND account_id = ? AND kind = ?
                     AND id != ?
                     AND id IN (
                       SELECT id FROM entities
                       WHERE server_id = ? AND account_id = ? AND kind = ?
                     )""",
                arrayOf(
                    session.serverId, session.accountId, MomentAttemptKind,
                    ActiveMomentAttemptId,
                    session.serverId, session.accountId, MomentPublicationKind,
                ),
            )
            saveEntity(
                session = session,
                kind = MomentAttemptKind,
                id = attempt.postId,
                value = attempt.toJson(),
            )
            saveEntity(
                session = session,
                kind = MomentAttemptKind,
                id = ActiveMomentAttemptId,
                value = JSONObject().put("post_id", attempt.postId),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    internal fun <T> clearActiveMomentAttempt(
        session: Session,
        exceptPostId: String? = null,
        commit: () -> T,
    ): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val active = activeMomentAttemptId(session)
            if (active != null && active != exceptPostId) {
                deleteEntity(session = session, kind = MomentAttemptKind, id = ActiveMomentAttemptId)
            }
            val result = commit()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    internal fun clearMomentAttempt(session: Session, postId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            deleteEntity(session = session, kind = MomentAttemptKind, id = postId)
            deleteActiveAttemptIfMatches(session = session, postId = postId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 按帖子记录回执与草稿消费，最近确认供编辑器恢复使用。 */
    internal fun confirmMomentPublication(
        session: Session,
        receipt: JSONObject,
        sourceDraftId: String?,
        advanceLatest: Boolean = true,
    ) {
        readProjection {
            val postId = receipt.getString("id")
            val draftId = sourceDraftId ?: momentPublication(session, postId)?.consumedDraftId
            val marker = JSONObject()
                .put("post_id", postId)
                .put("draft_id", draftId ?: JSONObject.NULL)
            saveConfirmedProjection(session, SyncKind.Moment, receipt)
            saveEntity(session = session, kind = MomentPublicationKind, id = postId, value = marker)
            val latest = momentPublication(session)
            if (advanceLatest || latest == null || latest.postId == postId) {
                saveEntity(
                    session = session,
                    kind = MomentPublicationKind,
                    id = LatestMomentPublicationId,
                    value = marker,
                )
            }
            deleteEntity(session = session, kind = MomentAttemptKind, id = postId)
            deleteActiveAttemptIfMatches(session = session, postId = postId)
        }
    }

    /** 同步已落盘本人动态时按精确 ID 补写单帖确认标记，不改写权威投影也不回退较新 latest。 */
    internal fun settleSyncedMomentPublication(
        session: Session,
        postId: String,
        sourceDraftId: String?,
    ): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val row = entity(session, SyncKind.Moment.entity, postId)
            if (row == null || row.optBoolean("deleted") || row.optString("author_id") != session.accountId) {
                return false
            }
            val latest = momentPublication(session)
            val draftId = sourceDraftId ?: momentPublication(session, postId)?.consumedDraftId
            val marker = JSONObject()
                .put("post_id", postId)
                .put("draft_id", draftId ?: JSONObject.NULL)
            saveEntity(session = session, kind = MomentPublicationKind, id = postId, value = marker)
            if (latest == null || latest.postId == postId) {
                saveEntity(
                    session = session,
                    kind = MomentPublicationKind,
                    id = LatestMomentPublicationId,
                    value = marker,
                )
            }
            deleteEntity(session = session, kind = MomentAttemptKind, id = postId)
            deleteActiveAttemptIfMatches(session = session, postId = postId)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    internal fun historyWindows(session: Session, conversationId: String?): List<Pair<String, JSONObject>> {
        val scope = if (conversationId == null) "" else " AND id = ?"
        val arguments = listOfNotNull(session.serverId, session.accountId, conversationId).toTypedArray()
        return readableDatabase.rawQuery(
            """SELECT id, payload FROM entities WHERE server_id = ? AND account_id = ?
               AND kind = 'chat_window'$scope""",
            arguments,
        ).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0) to JSONObject(rows.getString(1))) }
        }
    }

    /** 写入回执可能先于较旧的同步页到达，采用服务端较新的投影。 */
    internal fun saveRevisionedEntity(session: Session, kind: String, value: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            applyRevisionedEntity(session, kind, value)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun applyRevisionedEntity(session: Session, kind: String, value: JSONObject) {
        val id = value.getString("id")
        val current = entity(session, kind, id)?.getLong("revision") ?: 0L
        if (value.getLong("revision") > current) saveEntity(session, kind, id, value)
    }

    /** 隐藏标记占用同一个实体位置，内存投影也能按版本应用删除。 */
    internal data class EntityChange(val kind: String, val id: String, val value: JSONObject?)

    internal fun changes(session: Session, after: Long, through: Long): List<EntityChange> {
        val result = mutableListOf<EntityChange>()
        readableDatabase
            .rawQuery(
                """SELECT kind, id, payload FROM entities
                   WHERE server_id = ? AND account_id = ? AND revision > ? AND revision <= ?
                     AND kind NOT IN ('message', 'chat_window', 'shared_avatar', ?) ORDER BY revision""",
                arrayOf(session.serverId, session.accountId, after.toString(), through.toString(), MomentAttemptKind),
            )
            .use {
                while (it.moveToNext()) {
                    val kind = it.getString(0)
                    val value = it.getString(2)?.let(::JSONObject)
                    result.add(EntityChange(kind, it.getString(1), value?.takeUnless {
                        it.optBoolean("deleted")
                    }))
                }
            }
        return result
    }

    internal fun lastRevision(session: Session): Long = readableDatabase.rawQuery(
        "SELECT coalesce(max(revision), 0) FROM entities WHERE server_id = ? AND account_id = ?",
        arrayOf(session.serverId, session.accountId),
    ).use { row ->
        row.moveToFirst()
        row.getLong(0)
    }

    internal fun changedTimelines(session: Session, after: Long, through: Long): List<String> = readableDatabase.rawQuery(
        """SELECT DISTINCT conversation_id FROM entities
           WHERE server_id = ? AND account_id = ? AND kind = 'message' AND revision > ? AND revision <= ?""",
        arrayOf(session.serverId, session.accountId, after.toString(), through.toString()),
    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }

    internal fun recentMessages(
        session: Session, conversation: String, cutoff: Long? = null, limit: Int = 40,
    ): List<ChatMessage> = timelineRows(session, conversation, cutoff, limit).map(ChatMessage::from)

    internal fun timelineRows(
        session: Session, conversation: String, cutoff: Long?, limit: Int,
    ): List<JSONObject> = readableDatabase.rawQuery(
        """SELECT payload FROM entities WHERE server_id = ? AND account_id = ? AND conversation_id = ?
           AND message_seq <= ?
           ORDER BY message_seq DESC LIMIT ?""",
        arrayOf(session.serverId, session.accountId, conversation, (cutoff ?: Long.MAX_VALUE).toString(), limit.toString()),
    ).use { rows ->
        buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0))) }.asReversed()
    }

    /** 批量扫描当前分区，以会话截止位过滤后再解码消息。 */
    internal fun searchTimeline(
        session: Session,
        conversationId: String?,
        scopes: Map<String, HistoryAccess>,
        term: String,
        before: Long,
        limit: Int,
        context: CoroutineContext,
    ): List<ChatMessage> {
        val scope = if (conversationId == null) "" else " AND conversation_id = ?"
        val arguments = listOfNotNull(session.serverId, session.accountId, before.toString(), conversationId).toTypedArray()
        return readableDatabase.rawQuery(
            """SELECT conversation_id, message_seq, payload FROM entities
               WHERE server_id = ? AND account_id = ? AND kind = 'message' AND message_seq < ?$scope
               ORDER BY message_seq DESC""",
            arguments,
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

    fun saveDraft(session: Session, conversationId: String, draft: ChatDraft) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            writeDraft(session, conversationId, draft)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun writeDraft(session: Session, conversationId: String, draft: ChatDraft) {
        val args = arrayOf(session.serverId, session.accountId, conversationId)
        if (draft.isEmpty) {
            writableDatabase.delete(
                "drafts",
                "server_id = ? AND account_id = ? AND conversation_id = ?",
                args,
            )
        } else {
            writableDatabase.insertWithOnConflict(
                "drafts",
                null,
                ContentValues().apply {
                    put("server_id", session.serverId)
                    put("account_id", session.accountId)
                    put("conversation_id", conversationId)
                    put("text", draft.text)
                    put("links", draft.links().toString())
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
    }

    fun drafts(session: Session): Map<String, ChatDraft> {
        val values = mutableMapOf<String, ChatDraft>()
        readableDatabase
            .rawQuery(
                "SELECT conversation_id, text, links FROM drafts WHERE server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            .use {
                while (it.moveToNext()) {
                    values[it.getString(0)] =
                        ChatDraft.from(
                            text = it.getString(1),
                            links = JSONObject(it.getString(2)),
                        )
                }
            }
        return values
    }

    fun enqueue(
        session: Session,
        conversationId: String,
        id: String,
        text: String,
        links: MessageLinks = MessageLinks(),
        membershipId: String? = null,
        originalDraft: ChatDraft? = null,
        status: String = "pending",
        createdAt: String = java.time.Instant.now().toString(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow(
                "outbox",
                null,
                ContentValues().apply {
                    put("server_id", session.serverId)
                    put("account_id", session.accountId)
                    put("id", id)
                    put("conversation_id", conversationId)
                    put("text", text)
                    put("links", links.cached().put("draft", originalDraft?.links() ?: JSONObject.NULL).toString())
                    put("created_at", createdAt)
                    put("status", status)
                    put("membership_id", membershipId)
                },
            )
            if (originalDraft != null) {
                val storedVersion = draftVersion(session, conversationId)
                if (storedVersion != null && storedVersion <= originalDraft.updatedAt) {
                    writeDraft(session, conversationId, ChatDraft())
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    internal fun enqueue(session: Session, message: ChatMessage) = enqueue(
        session = session,
        conversationId = message.conversationId,
        id = message.id,
        text = message.text,
        links = message.links,
        membershipId = message.membershipId,
        originalDraft = message.originalDraft,
        status = message.status,
        createdAt = message.createdAt,
    )

    internal fun nextPending(session: Session, conversation: String): ChatMessage? =
        readOutbox(session, conversation).firstOrNull()

    fun outbox(session: Session): List<ChatMessage> = readOutbox(session)

    private fun readOutbox(session: Session, pendingConversation: String? = null): List<ChatMessage> {
        val pending = pendingConversation?.let { " AND conversation_id = ? AND status = 'pending'" }.orEmpty()
        val arguments = listOfNotNull(session.serverId, session.accountId, pendingConversation).toTypedArray()
        val limit = if (pendingConversation == null) "" else " LIMIT 1"
        val result = mutableListOf<ChatMessage>()
        readableDatabase
            .rawQuery(
                """SELECT id, conversation_id, text, created_at, status, links, membership_id FROM outbox
                   WHERE server_id = ? AND account_id = ?$pending ORDER BY rowid$limit""",
                arguments,
            )
            .use {
                while (it.moveToNext()) result.add(
                    ChatMessage(
                        id = it.getString(0),
                        conversationId = it.getString(1),
                        seq = 0,
                        senderKind = "user",
                        senderName = "",
                        text = it.getString(2),
                        createdAt = it.getString(3),
                        status = it.getString(4),
                        senderId = session.accountId,
                        links = MessageLinks.from(JSONObject(it.getString(5))),
                        membershipId = it.getString(6),
                        originalDraft = JSONObject(it.getString(5)).optJSONObject("draft")?.let { saved ->
                            ChatDraft.from(text = it.getString(2), links = saved)
                        },
                    )
                )
            }
        return result
    }

    fun outboxStatus(session: Session, id: String, status: String) {
        writableDatabase.update(
            "outbox",
            ContentValues().apply { put("status", status) },
            "server_id = ? AND account_id = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    fun retryOutbox(
        session: Session,
        conversationId: String,
        id: String,
        membershipId: String?,
    ): Boolean =
        writableDatabase.update(
            "outbox",
            ContentValues().apply {
                put("status", "pending")
                put("membership_id", membershipId)
            },
            "server_id = ? AND account_id = ? AND conversation_id = ? AND id = ? AND status = 'failed'",
            arrayOf(session.serverId, session.accountId, conversationId, id),
        ) > 0

    internal fun confirmUpload(session: Session, id: String, links: MessageLinks) {
        writableDatabase.update(
            "outbox",
            ContentValues().apply { put("links", links.cached().toString()) },
            "server_id = ? AND account_id = ? AND id = ? AND status = 'pending'",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    internal fun draftVersion(session: Session, conversationId: String): Long? =
        readableDatabase.rawQuery(
            "SELECT links FROM drafts WHERE server_id = ? AND account_id = ? AND conversation_id = ?",
            arrayOf(session.serverId, session.accountId, conversationId),
        ).use { row -> if (row.moveToFirst()) JSONObject(row.getString(0)).getLong("updated_at") else null }

    /** 草稿和待发条目在同一次提交中交换位置。 */
    fun restoreDraft(
        session: Session,
        message: ChatMessage,
        expectedVersion: Long?,
        retained: Boolean = false,
        revisionFloor: Long = expectedVersion ?: 0,
        allowedHiddenVersions: Set<Long> = emptySet(),
    ): ChatDraft? {
        val draft = checkNotNull(message.originalDraft).touched(after = maxOf(expectedVersion ?: 0, revisionFloor))
        val db = writableDatabase
        db.beginTransaction()
        try {
            val currentVersion = draftVersion(session, message.conversationId)
            val matched = currentVersion == expectedVersion ||
                (retained && expectedVersion == null && currentVersion != null && currentVersion in allowedHiddenVersions)
            if (!matched) return null
            if (!retained && db.delete(
                "outbox",
                "server_id = ? AND account_id = ? AND id = ? AND status = 'failed'",
                arrayOf(session.serverId, session.accountId, message.id),
            ) == 0) return null
            writeDraft(session, message.conversationId, draft)
            db.setTransactionSuccessful()
            return draft
        } finally {
            db.endTransaction()
        }
    }

    /** 发送应答已持久化，后续增量可以独立推进游标。 */
    fun confirmSent(session: Session, message: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = message.getString("id")
            if (entity(session, "message", id) == null) saveEntity(session, "message", id, message)
            clearOutbox(session, id)
            trimTimeline(session, message.getString("conversation_id"))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 只合入本次确认的已读位置，保留可能提前抵达的会话摘要。 */
    internal fun confirmRead(session: Session, receipt: JSONObject, generation: String?) {
        val id = receipt.getString("id")
        val current = entity(session, "conversation", id) ?: return
        val currentGeneration = current.optString("membership_id").takeUnless { current.isNull("membership_id") }
        if (generation != currentGeneration) return
        val confirmed = receipt.getLong("read_seq")
        if (confirmed <= current.getLong("read_seq")) return
        current.put("read_seq", confirmed)
        if (receipt.getLong("last_seq") >= current.getLong("last_seq")) {
            current.put("unread", receipt.getInt("unread"))
        }
        saveEntity(session, "conversation", id, current)
    }

    private fun trimTimeline(session: Session, conversationId: String) {
        writableDatabase.execSQL(
            """DELETE FROM entities WHERE server_id = ? AND account_id = ?
               AND kind = 'message' AND conversation_id = ? AND message_seq < (
                 SELECT message_seq FROM entities WHERE server_id = ? AND account_id = ?
                   AND kind = 'message' AND conversation_id = ? ORDER BY message_seq DESC LIMIT 1 OFFSET 159
               )""",
            arrayOf(session.serverId, session.accountId, conversationId, session.serverId, session.accountId, conversationId),
        )
    }

    private fun clearOutbox(session: Session, id: String) {
        writableDatabase.delete(
            "outbox",
            "server_id = ? AND account_id = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    /** 返回本次快照是否建立了回退后的新数据基线。 */
    internal fun applyPage(session: Session, page: SyncPage, replace: Boolean = false): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ensureAccount(session)
            val account = arrayOf(session.serverId, session.accountId)
            val rewind = replace && page.cursor < cursor(session)
            if (replace) {
                val retained = if (rewind) "" else " AND kind NOT IN ('message', 'chat_window')"
                db.delete(
                    "entities",
                    "server_id = ? AND account_id = ? AND kind NOT IN (?, ?)$retained",
                    account + MomentPublicationKind + MomentAttemptKind,
                )
                db.execSQL("UPDATE accounts SET snapshot = snapshot + 1 WHERE server_id = ? AND account_id = ?", account)
                if (rewind) restageOutboxMedia(session)
                page.baseSettings?.let {
                    saveConfirmedProjection(session, SyncKind.Defaults, JSONObject(it.defaults.toString()))
                    saveConfirmedProjection(session, SyncKind.ActivityLimits, JSONObject(it.activityLimits.toString()))
                }
            }
            val appliedThrough = if (replace) 0 else cursor(session)
            val timelineEpoch = snapshotVersion(session)
            val timelines = mutableSetOf<String>()
            for (event in page.events) {
                if (event.seq <= appliedThrough) continue
                val kind = event.kind
                when {
                    "projection_seq" in event.payload -> saveConfirmedProjection(
                        session = session,
                        kind = kind,
                        value = JSONObject(event.payload.toString()),
                        replace = rewind,
                    )
                    kind == SyncKind.ConversationHidden ->
                        saveEntity(
                            session = session,
                            kind = kind.entity,
                            id = event.id,
                            value = null,
                        )
                    kind == SyncKind.Contact || kind == SyncKind.SharedGroup -> applyRevisionedEntity(
                        session, kind.entity, JSONObject(event.payload.toString()),
                    )
                    kind == SyncKind.Message -> {
                        val message = JSONObject(event.payload.toString())
                        if (message.has("delivery_membership_id")) {
                            message.put("sync_snapshot", timelineEpoch)
                        } else {
                            preserveDelivery(session, event.id, message)
                        }
                        saveEntity(session, kind.entity, event.id, message)
                        clearOutbox(session, event.id)
                        timelines.add(message.getString("conversation_id"))
                    }
                    else -> {
                        saveEntity(
                            session,
                            kind.entity,
                            event.id,
                            JSONObject(event.payload.toString()),
                        )
                    }
                }
            }
            if (replace) {
                db.execSQL(
                    """DELETE FROM entities WHERE server_id = ? AND account_id = ?
                       AND kind IN ('message', 'chat_window')
                       AND CASE WHEN kind = 'message' THEN conversation_id ELSE id END NOT IN (
                           SELECT id FROM entities WHERE server_id = ? AND account_id = ?
                           AND kind = 'conversation' AND payload IS NOT NULL
                       )""",
                    account + account,
                )
            }
            for (recent in page.recentUnread) {
                val message = recent.payload()
                preserveDelivery(session, recent.id, message)
                saveEntity(session, "message", recent.id, message)
                clearOutbox(session, recent.id)
                timelines.add(recent.conversationId)
            }
            for (conversationId in timelines) trimTimeline(session, conversationId)
            db.update(
                "accounts",
                ContentValues().apply {
                    put("cursor", maxOf(appliedThrough, page.cursor))
                },
                "server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            db.setTransactionSuccessful()
            return rewind
        } finally {
            db.endTransaction()
        }
    }

    /** 回退前的上传确认随旧数据失效，待发送附件仍可使用本机副本。 */
    private fun restageOutboxMedia(session: Session) {
        for (message in outbox(session)) {
            val asset = message.links.asset ?: continue
            if (asset.id != message.id || asset.status == "staged") continue
            val staged = asset.copy(status = "staged")
            writableDatabase.update(
                "outbox",
                ContentValues().apply {
                    put("links", message.links.copy(asset = staged).cached().toString())
                },
                "server_id = ? AND account_id = ? AND id = ?",
                arrayOf(session.serverId, session.accountId, message.id),
            )
        }
    }

    private fun preserveDelivery(session: Session, id: String, payload: JSONObject) {
        val existing = entity(session, "message", id) ?: return
        if (existing.has("sync_snapshot") && existing.has("delivery_membership_id")) {
            payload.put("sync_snapshot", existing.getLong("sync_snapshot"))
            payload.put("delivery_membership_id", existing.get("delivery_membership_id"))
        }
    }
}
