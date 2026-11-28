package local.aichat.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.Instant
import org.json.JSONObject

/** 草稿与待发消息共用本地事务，发送、恢复和重试沿用同一消息标识。 */
internal class ChatSubmissionStore(private val database: LocalStore) {
    private val readableDatabase get() = database.readableDatabase
    private val writableDatabase get() = database.writableDatabase

    internal fun createTables(db: SupportSQLiteDatabase) {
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
            writableDatabase.insert(
                "drafts",
                SQLiteDatabase.CONFLICT_REPLACE,
                ContentValues().apply {
                    put("server_id", session.serverId)
                    put("account_id", session.accountId)
                    put("conversation_id", conversationId)
                    put("text", draft.text)
                    put("links", draft.links().toString())
                },
            )
        }
    }

    fun drafts(session: Session): Map<String, ChatDraft> {
        val values = mutableMapOf<String, ChatDraft>()
        readableDatabase
            .query(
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
        createdAt: String = Instant.now().toString(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insert(
                "outbox",
                SQLiteDatabase.CONFLICT_NONE,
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
            .query(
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

    fun markFailed(session: Session, id: String) {
        writableDatabase.update(
            "outbox",
            SQLiteDatabase.CONFLICT_NONE,
            ContentValues().apply { put("status", "failed") },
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
            SQLiteDatabase.CONFLICT_NONE,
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
            SQLiteDatabase.CONFLICT_NONE,
            ContentValues().apply { put("links", links.cached().toString()) },
            "server_id = ? AND account_id = ? AND id = ? AND status = 'pending'",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    internal fun draftVersion(session: Session, conversationId: String): Long? =
        readableDatabase.query(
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

    fun removeDelivered(session: Session, id: String) {
        writableDatabase.delete(
            "outbox",
            "server_id = ? AND account_id = ? AND id = ?",
            arrayOf(session.serverId, session.accountId, id),
        )
    }

    /** 回退前的上传确认随旧数据失效，待发送附件仍可使用本机副本。 */
    fun restageUploads(session: Session) {
        for (message in outbox(session)) {
            val asset = message.links.asset ?: continue
            if (asset.id != message.id || asset.status == "staged") continue
            val staged = asset.copy(status = "staged")
            writableDatabase.update(
                "outbox",
                SQLiteDatabase.CONFLICT_NONE,
                ContentValues().apply {
                    put("links", message.links.copy(asset = staged).cached().toString())
                },
                "server_id = ? AND account_id = ? AND id = ?",
                arrayOf(session.serverId, session.accountId, message.id),
            )
        }
    }
}
