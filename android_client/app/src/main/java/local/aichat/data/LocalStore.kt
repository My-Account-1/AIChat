package local.aichat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

private const val SchemaVersion = 1

/** 缓存按服务器和账号分区，整页投影与游标原子提交。 */
class LocalStore(context: Context, databaseName: String = "aichat.db") :
    SQLiteOpenHelper(context, databaseName, null, SchemaVersion) {
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)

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
        for (table in listOf("sessions", "accounts", "entities", "drafts", "outbox")) db
            .execSQL("DROP TABLE IF EXISTS $table")
        onCreate(db)
        clearActive()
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

    fun saveSession(session: Session) {
        writableDatabase.insertWithOnConflict(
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
        address = session.address
        preferences.edit()
            .putString("active_server", session.serverId)
            .putString("active_account", session.accountId)
            .commit()
    }

    fun activeSession(): Session? {
        val server = preferences.getString("active_server", null) ?: return null
        val account = preferences.getString("active_account", null) ?: return null
        return session(server, account)
    }

    fun clearActive() {
        preferences.edit().remove("active_server").remove("active_account").commit()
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
            "server_id = ? AND account_id = ? AND session_id = ?",
            arrayOf(session.serverId, session.accountId, session.id),
        )
        clearActive()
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
                     AND kind NOT IN ('message', 'chat_window', 'shared_avatar') ORDER BY revision""",
                arrayOf(session.serverId, session.accountId, after.toString(), through.toString()),
            )
            .use {
                while (it.moveToNext()) {
                    val kind = it.getString(0)
                    val value = it.getString(2)?.let(::JSONObject)
                    result.add(EntityChange(kind, it.getString(1), value?.takeUnless {
                        kind == SyncKind.Preset.entity && it.optBoolean("deleted")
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
            if (originalDraft != null && draftVersion(session, conversationId) == originalDraft.updatedAt) {
                writeDraft(session, conversationId, ChatDraft())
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

    fun retryOutbox(session: Session, id: String, membershipId: String?) {
        writableDatabase.update(
            "outbox",
            ContentValues().apply {
                put("status", "pending")
                put("membership_id", membershipId)
            },
            "server_id = ? AND account_id = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    internal fun confirmUpload(session: Session, id: String, links: MessageLinks) {
        writableDatabase.update(
            "outbox",
            ContentValues().apply { put("links", links.cached().toString()) },
            "server_id = ? AND account_id = ? AND id = ? AND status = 'pending'",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    private fun draftVersion(session: Session, conversationId: String): Long? =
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
    ): ChatDraft? {
        val draft = checkNotNull(message.originalDraft).touched(after = expectedVersion ?: 0)
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (draftVersion(session, message.conversationId) != expectedVersion) return null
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

    /** 历史响应写入时读取当前持久化的会话范围。 */
    internal fun historyScope(session: Session, id: String): HistoryAccess? {
        entity(session, "shared_group", id)?.let { group ->
            return HistoryAccess.sharedGroup(
                state = group.getString("state"),
                membership = group.getString("membership_id"),
                cutoff = if (group.isNull("cutoff")) null else group.getLong("cutoff"),
            )
        }
        entity(session, "group", id)?.let { group ->
            return HistoryAccess.personalGroup(group.getString("state"))
        }
        val summary = entity(session, "conversation", id) ?: return null
        if (summary.getString("type") == "private") {
            return entity(session, "role", summary.getString("role_id"))?.getString("state")
                ?.let(HistoryAccess::role)
        }
        if (summary.getString("type") != "human") return null
        return readableDatabase.rawQuery(
            """SELECT payload FROM entities WHERE server_id = ? AND account_id = ? AND kind = 'contact'
               AND payload IS NOT NULL""",
            arrayOf(session.serverId, session.accountId),
        ).use { rows ->
            while (rows.moveToNext()) {
                val value = JSONObject(rows.getString(0))
                if (value.optionalString("conversation_id") == id) return HumanContact.from(value).historyAccess
            }
            null
        }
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
                db.delete("entities", "server_id = ? AND account_id = ?$retained", account)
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
                    kind == SyncKind.MomentHidden || kind == SyncKind.ConversationHidden ->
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
