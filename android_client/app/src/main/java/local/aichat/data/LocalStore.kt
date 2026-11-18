package local.aichat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID
import org.json.JSONObject

/** 缓存按服务器和账号分区，整页投影与游标原子提交。 */
class LocalStore(context: Context, databaseName: String = "aichat.db") :
    SQLiteOpenHelper(context, databaseName, null, 2) {
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val vault = TokenVault()

    val deviceId: String =
        preferences.getString("device", null)
            ?: UUID.randomUUID().toString().also {
                preferences.edit().putString("device", it).commit()
            }
    var address: String
        get() = preferences.getString("address", "")!!
        set(value) {
            preferences.edit().putString("address", value).commit()
        }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE sessions(server_id TEXT, account_id TEXT, address TEXT NOT NULL, token TEXT NOT NULL, used_at INTEGER NOT NULL, PRIMARY KEY(server_id, account_id))"
        )
        db.execSQL(
            "CREATE TABLE accounts(server_id TEXT, account_id TEXT, profile TEXT, catalog TEXT, cursor INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(server_id, account_id))"
        )
        db.execSQL(
            "CREATE TABLE events(server_id TEXT, account_id TEXT, id TEXT, seq INTEGER NOT NULL, kind TEXT NOT NULL, entity_id TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(server_id, account_id, id))"
        )
        db.execSQL(
            "CREATE TABLE entities(server_id TEXT, account_id TEXT, kind TEXT, id TEXT, payload TEXT NOT NULL, PRIMARY KEY(server_id, account_id, kind, id))"
        )
        db.execSQL(
            "CREATE TABLE drafts(server_id TEXT, account_id TEXT, conversation_id TEXT, text TEXT NOT NULL, PRIMARY KEY(server_id, account_id, conversation_id))"
        )
        db.execSQL(
            "CREATE TABLE outbox(server_id TEXT, account_id TEXT, id TEXT, conversation_id TEXT NOT NULL, text TEXT NOT NULL, created_at TEXT NOT NULL, status TEXT NOT NULL, PRIMARY KEY(server_id, account_id, id))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        for (table in listOf("sessions", "accounts", "events", "entities", "drafts", "outbox")) db
            .execSQL("DROP TABLE IF EXISTS $table")
        onCreate(db)
        clearActive()
    }

    fun session(serverId: String? = null): Session? {
        val where = if (serverId == null) null else "server_id = ?"
        val args = serverId?.let { arrayOf(it) }
        readableDatabase.query("sessions", null, where, args, null, null, "used_at DESC", "1").use {
            if (!it.moveToFirst()) return null
            return Session(
                serverId = it.getString(it.getColumnIndexOrThrow("server_id")),
                accountId = it.getString(it.getColumnIndexOrThrow("account_id")),
                address = it.getString(it.getColumnIndexOrThrow("address")),
                token = vault.decrypt(it.getString(it.getColumnIndexOrThrow("token"))),
            )
        }
    }

    fun saveSession(session: Session) {
        writableDatabase.insertWithOnConflict(
            "sessions",
            null,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("address", session.address)
                put("token", vault.encrypt(session.token))
                put("used_at", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        address = session.address
        preferences.edit().putString("active_server", session.serverId).commit()
    }

    fun activeSession(): Session? =
        preferences.getString("active_server", null)?.let { session(it) }

    fun clearActive() {
        preferences.edit().remove("active_server").commit()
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
        writableDatabase.delete(
            "sessions",
            "server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        )
        clearActive()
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

    fun saveCatalog(session: Session, catalog: JSONObject) {
        ensureAccount(session)
        writableDatabase.update(
            "accounts",
            ContentValues().apply { put("catalog", catalog.toString()) },
            "server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        )
    }

    private fun ensureAccount(session: Session) {
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO accounts(server_id, account_id) VALUES (?, ?)",
            arrayOf(session.serverId, session.accountId),
        )
    }

    fun saveEntity(session: Session, kind: String, id: String, value: JSONObject) {
        writableDatabase.insertWithOnConflict(
            "entities",
            null,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("kind", kind)
                put("id", id)
                put("payload", value.toString())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun entities(session: Session, kind: String): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        readableDatabase
            .rawQuery(
                "SELECT payload FROM entities WHERE server_id = ? AND account_id = ? AND kind = ?",
                arrayOf(session.serverId, session.accountId, kind),
            )
            .use { while (it.moveToNext()) result.add(JSONObject(it.getString(0))) }
        return result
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
        if (draft == ChatDraft()) {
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
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
        if (draft.reference != null || draft.mentions.isNotEmpty())
            saveEntity(session, "draft_links", conversationId, draft.links())
        else
            writableDatabase.delete(
                "entities",
                "server_id = ? AND account_id = ? AND id = ? AND kind = 'draft_links'",
                args,
            )
    }

    fun drafts(session: Session): Map<String, ChatDraft> {
        val values = mutableMapOf<String, ChatDraft>()
        readableDatabase
            .rawQuery(
                """SELECT d.conversation_id, d.text, e.payload FROM drafts d LEFT JOIN entities e
                   ON e.server_id = d.server_id AND e.account_id = d.account_id
                   AND e.id = d.conversation_id AND e.kind = 'draft_links'
                   WHERE d.server_id = ? AND d.account_id = ?""",
                arrayOf(session.serverId, session.accountId),
            )
            .use {
                while (it.moveToNext()) {
                    values[it.getString(0)] =
                        ChatDraft.from(
                            text = it.getString(1),
                            links = it.getString(2)?.let(::JSONObject),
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
        consumeDraft: Boolean = links.nudge == null,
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
                    put("created_at", java.time.Instant.now().toString())
                    put("status", "pending")
                },
            )
            if (links != MessageLinks())
                saveEntity(session, "outbox_links", id, links.cached())
            if (consumeDraft) writeDraft(session, conversationId, ChatDraft())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun outbox(session: Session): List<ChatMessage> {
        val result = mutableListOf<ChatMessage>()
        readableDatabase
            .rawQuery(
                """SELECT o.id, o.conversation_id, o.text, o.created_at, o.status, e.payload
                   FROM outbox o LEFT JOIN entities e ON e.server_id = o.server_id
                    AND e.account_id = o.account_id AND e.id = o.id AND e.kind = 'outbox_links'
                   WHERE o.server_id = ? AND o.account_id = ? ORDER BY o.created_at""",
                arrayOf(session.serverId, session.accountId),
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
                        links =
                            it.getString(5)?.let { value -> MessageLinks.from(JSONObject(value)) }
                                ?: MessageLinks(),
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

    /** 发送应答已持久化，后续增量可以独立推进游标。 */
    fun confirmSent(session: Session, message: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = message.getString("id")
            saveEntity(session, "message", id, message)
            clearOutbox(session, id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun clearOutbox(session: Session, id: String) {
        writableDatabase.delete(
            "outbox",
            "server_id = ? AND account_id = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, id),
        )
        writableDatabase.delete(
            "entities",
            "server_id = ? AND account_id = ? AND id = ? AND kind = 'outbox_links'",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    fun applyPage(session: Session, page: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ensureAccount(session)
            val events = page.getJSONArray("events")
            for (index in 0 until events.length()) {
                val event = events.getJSONObject(index)
                val inserted =
                    db.insertWithOnConflict(
                        "events",
                        null,
                        ContentValues().apply {
                            put("server_id", session.serverId)
                            put("account_id", session.accountId)
                            put("id", event.getString("id"))
                            put("seq", event.getLong("seq"))
                            put("kind", event.getString("kind"))
                            put("entity_id", event.getString("entity_id"))
                            put("payload", event.getJSONObject("payload").toString())
                        },
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                if (inserted == -1L) continue
                when (event.getString("kind")) {
                    "profile.upsert" ->
                        db.update(
                            "accounts",
                            ContentValues().apply {
                                put("profile", event.getJSONObject("payload").toString())
                            },
                            "server_id = ? AND account_id = ?",
                            arrayOf(session.serverId, session.accountId),
                        )
                    "preset.deleted", "moment.hidden" ->
                        db.delete(
                            "entities",
                            "server_id = ? AND account_id = ? AND kind = ? AND id = ?",
                            arrayOf(
                                session.serverId,
                                session.accountId,
                                event.getString("kind").substringBefore('.'),
                                event.getString("entity_id"),
                            ),
                        )
                    "role.upsert",
                    "conversation.upsert",
                    "group.upsert",
                    "sticker.upsert",
                    "message.upsert",
                    "preset.upsert",
                    "moment.upsert",
                    "activity_limits.upsert",
                    "defaults.upsert" -> {
                        val kind = event.getString("kind").substringBefore('.')
                        saveEntity(
                            session,
                            kind,
                            event.getString("entity_id"),
                            event.getJSONObject("payload"),
                        )
                        if (kind == "message") clearOutbox(session, event.getString("entity_id"))
                    }
                    else -> error("Unsupported event type")
                }
            }
            db.update(
                "accounts",
                ContentValues().apply {
                    put("cursor", maxOf(cursor(session), page.getLong("cursor")))
                },
                "server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
