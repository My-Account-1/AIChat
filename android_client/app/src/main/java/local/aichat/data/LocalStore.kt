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
import org.json.JSONObject

private const val SchemaVersion = 1

/** 本机连接指针持久化未获确认时抛出，由上层保留原运行态并提示重试。 */
internal class LocalPersistenceException(message: String) : IOException(message)

internal class LocalSchemaMismatch(message: String) : SQLiteException(message)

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
    internal val chatSubmissions = ChatSubmissionStore(database = this)
    internal val momentEditor = MomentEditorStore(store = this)
    internal val momentFeed = MomentFeedStore(store = this)
    internal val messages = LocalMessageStore(store = this)
    internal val characterAvatars = CharacterAvatarStore(local = this)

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
               conversation_id TEXT, message_seq INTEGER, in_timeline INTEGER NOT NULL DEFAULT 0,
               UNIQUE(server_id, account_id, kind, id))"""
        )
        db.execSQL(
            "CREATE INDEX entity_revisions ON entities(server_id, account_id, revision)"
        )
        messages.createTables(db)
        chatSubmissions.createTables(db)
        momentFeed.createTable(db)
        db.execSQL(
            """CREATE TABLE moment_editors(server_id TEXT, account_id TEXT, draft TEXT, attempt TEXT,
               PRIMARY KEY(server_id, account_id))"""
        )
        db.execSQL(
            """CREATE TABLE moment_publications(server_id TEXT, account_id TEXT, post_id TEXT,
               PRIMARY KEY(server_id, account_id, post_id))"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw LocalSchemaMismatch(
            "本机数据库结构号为 $oldVersion，当前版本要求 $newVersion。请清除应用数据后重新登录",
        )
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        val current = db.rawQuery(
            """SELECT COUNT(*) FROM sqlite_master WHERE type = 'table'
               AND name IN ('moment_comments', 'chat_history_items')""",
            null,
        ).use { row ->
            row.moveToFirst()
            row.getInt(0) == 2
        }
        if (!current) throw LocalSchemaMismatch("请清除应用数据后重新登录")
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
    ) = characterAvatars.applyReceipt(session, value) { projection ->
        saveProjectionValue(session = session, kind = kind, value = projection, replace = replace)
    }

    private fun saveProjectionValue(
        session: Session,
        kind: SyncKind,
        value: JSONObject,
        replace: Boolean,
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
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    internal fun entity(session: Session, kind: String, id: String): JSONObject? =
        readableDatabase.rawQuery(
            "SELECT payload FROM entities WHERE server_id = ? AND account_id = ? AND kind = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, kind, id),
        ).use { row -> if (row.moveToFirst()) row.getString(0)?.let(::JSONObject) else null }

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
                     AND kind NOT IN ('message', 'shared_avatar', '$CharacterAvatarEntity') ORDER BY revision""",
                arrayOf(session.serverId, session.accountId, after.toString(), through.toString()),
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

    /** 发送应答已持久化，后续增量可以独立推进游标。 */
    internal fun confirmSent(session: Session, message: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            messages.confirmSent(session, message)
            chatSubmissions.removeDelivered(session, message.getString("id"))
            messages.trimTimeline(session, message.getString("conversation_id"))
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

    /** 返回本次快照是否建立了回退后的新数据基线。 */
    internal fun applyPage(session: Session, page: SyncPage, replace: Boolean = false): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ensureAccount(session)
            val account = arrayOf(session.serverId, session.accountId)
            val rewind = replace && page.cursor < cursor(session)
            if (replace) {
                momentFeed.reset(session)
                val retained = if (rewind) "" else " AND kind != 'message'"
                db.delete(
                    "entities",
                    "server_id = ? AND account_id = ?$retained",
                    account,
                )
                db.execSQL("UPDATE accounts SET snapshot = snapshot + 1 WHERE server_id = ? AND account_id = ?", account)
                if (rewind) {
                    messages.clearWindows(session)
                    chatSubmissions.restageUploads(session)
                }
                page.baseSettings?.let {
                    saveConfirmedProjection(session, SyncKind.Defaults, JSONObject(it.defaults.toString()))
                    saveConfirmedProjection(session, SyncKind.ActivityLimits, JSONObject(it.activityLimits.toString()))
                }
            }
            characterAvatars.applyPage(session, page.characterAvatars)
            val appliedThrough = if (replace) 0 else cursor(session)
            val timelineEpoch = snapshotVersion(session)
            val timelines = mutableSetOf<String>()
            for (event in page.events) {
                if (event.seq <= appliedThrough) continue
                val kind = event.kind
                when {
                    kind.entity == "moment" -> momentFeed.applyEvent(session, event)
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
                        }
                        messages.applySynced(session, message)
                        chatSubmissions.removeDelivered(session, event.id)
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
            if (replace) messages.retainVisible(session)
            for (recent in page.recentUnread) {
                val message = recent.payload()
                messages.applySynced(session, message)
                chatSubmissions.removeDelivered(session, recent.id)
                timelines.add(recent.conversationId)
            }
            for (conversationId in timelines) messages.trimTimeline(session, conversationId)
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
}
