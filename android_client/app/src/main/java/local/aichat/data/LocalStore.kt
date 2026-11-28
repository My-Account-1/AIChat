package local.aichat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Callable
import kotlinx.serialization.SerializationException
import org.json.JSONObject

/** 本机登录状态未保存时保留原会话，由上层提示重试。 */
internal class LocalPersistenceException(cause: Throwable) : IOException("未能确认保存，请重试", cause)

/** 开发期已有数据库采用另一套结构，提示重新初始化应用数据。 */
internal class LocalSchemaMismatch(cause: Throwable) : SQLiteException("本机数据库结构已变化，请清除应用数据后重新登录") {
    init {
        initCause(cause)
    }
}

/** 缓存按服务器和账号分区，整页投影与游标原子提交。 */
class LocalStore(context: Context, databaseName: String = "aichat.db") : Closeable {
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val room = Room.databaseBuilder(
        context = context.applicationContext,
        klass = AppDatabase::class.java,
        name = databaseName,
    ).addCallback(object : RoomDatabase.Callback() {
        override fun onCreate(db: SupportSQLiteDatabase) {
            createLegacyTables(db)
        }
    }).build()
    private val database by lazy {
        try {
            room.openHelper.writableDatabase
            room
        } catch (error: IllegalStateException) {
            val message = error.message.orEmpty()
            if (message.startsWith("Pre-packaged database has an invalid schema") ||
                message.startsWith("Room cannot verify the data integrity") ||
                message.startsWith("A migration from ")
            ) {
                throw LocalSchemaMismatch(error)
            }
            throw error
        }
    }
    internal val readableDatabase: SupportSQLiteDatabase
        get() = database.openHelper.readableDatabase
    internal val writableDatabase: SupportSQLiteDatabase
        get() = database.openHelper.writableDatabase
    private val connections: ConnectionDao
        get() = database.connections()

    internal val chatSubmissions = ChatSubmissionStore(database = this)
    internal val momentEditor = MomentEditorStore(store = this)
    internal val momentFeed = MomentFeedStore(store = this)
    internal val messages = LocalMessageStore(store = this)
    internal val characterAvatars = CharacterAvatarStore(local = this)

    val deviceId: String by lazy {
        synchronized(preferences) {
            preferences.getString("device", null) ?: UUID.randomUUID().toString().also { id ->
                preferences.edit().putString("device", id).commit()
            }
        }
    }

    val address: String
        get() = connections.address().orEmpty()

    private fun createLegacyTables(db: SupportSQLiteDatabase) {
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

    /** 地址和可恢复的会话从同一笔数据库提交生效。 */
    internal fun selectConnection(address: String, serverId: String): Session? = persistConnection {
        val session = lastSession(serverId)?.takeIf { it.address == address }
        select(
            ActiveConnection(
                address = address,
                serverId = session?.serverId,
                accountId = session?.accountId,
            ),
        )
        session?.session()
    }

    /** 登录凭据、所选账号和登录回执中的资料一起写入，返回被替换的会话。 */
    internal fun saveSession(session: Session, profile: Profile): Session? = persistConnection {
        val previous = findSession(serverId = session.serverId, accountId = session.accountId)
        saveProfile(session, profile, replace = true)
        save(
            StoredSession(
                serverId = session.serverId,
                accountId = session.accountId,
                address = session.address,
                sessionId = session.id,
                keyAlias = session.keyAlias,
                usedAt = System.currentTimeMillis(),
            ),
        )
        select(
            ActiveConnection(
                address = session.address,
                serverId = session.serverId,
                accountId = session.accountId,
            ),
        )
        previous?.session()
    }

    fun activeSession(): Session? = connections.activeSession()?.session()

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

    private fun <T> persistConnection(block: ConnectionDao.() -> T): T {
        val dao = connections
        return try {
            database.runInTransaction(Callable { dao.block() })
        } catch (error: SQLiteException) {
            throw LocalPersistenceException(error)
        }
    }

    /** 只有仍登记在库里的会话能清除当前指针，提交后释放对应设备密钥。 */
    fun forget(session: Session) {
        persistConnection {
            val removed = delete(serverId = session.serverId, accountId = session.accountId, sessionId = session.id)
            if (removed > 0) {
                clearSelection(serverId = session.serverId, accountId = session.accountId)
            }
        }
        DeviceKeys.delete(session.keyAlias)
    }

    override fun close() = room.close()

    fun cache(session: Session): CachedAccount {
        readableDatabase
            .query(
                "SELECT profile, catalog, cursor FROM accounts WHERE server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            .use {
                if (!it.moveToFirst()) return CachedAccount(null, 0, null)
                return CachedAccount(
                    profile = it.getString(0)?.let { value -> wireJson.decodeFromString<Profile>(value) },
                    catalog = it.getString(1)?.let(::JSONObject),
                    cursor = it.getLong(2),
                )
            }
    }

    fun cursor(session: Session): Long =
        readableDatabase
            .query(
                "SELECT cursor FROM accounts WHERE server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }

    internal fun snapshotVersion(session: Session): Long =
        readableDatabase.query(
            "SELECT snapshot FROM accounts WHERE server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun saveCatalog(session: Session, catalog: JSONObject) {
        ensureAccount(session)
        writableDatabase.update(
            "accounts",
            SQLiteDatabase.CONFLICT_NONE,
            ContentValues().apply { put("catalog", catalog.toString()) },
            "server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        )
    }

    /** 登录、资料回执及同步页共用同一个账号资料投影。 */
    internal fun saveProfile(session: Session, profile: Profile, replace: Boolean = false) {
        val account = arrayOf(session.serverId, session.accountId)
        if (!replace) {
            val current = readableDatabase.query(
                "SELECT profile FROM accounts WHERE server_id = ? AND account_id = ?",
                account,
            ).use { row ->
                if (row.moveToFirst()) row.getString(0)?.let { wireJson.decodeFromString<Profile>(it) }
                else null
            }
            if (current != null && skipsProjection(profile.projectionSeq, current.projectionSeq) { profile == current }) return
        }
        ensureAccount(session)
        writableDatabase.update(
            "accounts",
            SQLiteDatabase.CONFLICT_NONE,
            ContentValues().apply { put("profile", wireJson.encodeToString(Profile.serializer(), profile)) },
            "server_id = ? AND account_id = ?",
            account,
        )
    }

    /** 实体回执和同步共用资料版本，增量游标由整页同步维护。 */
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
        val current = entity(session, kind.entity, id)
        if (!replace && current != null) {
            val version = value.getLong("projection_seq")
            val previous = current.optLong("projection_seq")
            if (skipsProjection(version, previous) { current.toString() == value.toString() }) return
        }
        saveEntity(session, kind.entity, id, value)
    }

    private inline fun skipsProjection(version: Long, previous: Long, unchanged: () -> Boolean): Boolean =
        version < previous || version == previous && (version > 0 || unchanged())

    private fun ensureAccount(session: Session) {
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO accounts(server_id, account_id) VALUES (?, ?)",
            arrayOf(session.serverId, session.accountId),
        )
    }

    fun saveEntity(session: Session, kind: String, id: String, value: JSONObject?) {
        writableDatabase.insert(
            "entities",
            SQLiteDatabase.CONFLICT_REPLACE,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("kind", kind)
                put("id", id)
                put("payload", value?.toString())
            },
        )
    }

    internal fun entity(session: Session, kind: String, id: String): JSONObject? =
        readableDatabase.query(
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
            .query(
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

    internal fun lastRevision(session: Session): Long = readableDatabase.query(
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
                    kind == SyncKind.Profile -> {
                        val profile = try {
                            wireJson.decodeFromJsonElement(Profile.serializer(), event.payload)
                        } catch (error: SerializationException) {
                            throw IOException("同步响应格式不正确", error)
                        }
                        saveProfile(session, profile, replace = rewind)
                    }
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
                SQLiteDatabase.CONFLICT_NONE,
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
