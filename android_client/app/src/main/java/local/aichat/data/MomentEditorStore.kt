package local.aichat.data

import org.json.JSONObject

/** 本机发帖编辑状态与正式帖子共用 LocalStore 的 SQLite 事务。 */
internal class MomentEditorStore(private val store: LocalStore) {
    private fun key(session: Session) = arrayOf(session.serverId, session.accountId)

    fun read(session: Session): MomentEditorState = store.readableDatabase.rawQuery(
        "SELECT draft, attempt FROM moment_editors WHERE server_id = ? AND account_id = ?",
        key(session),
    ).use { row ->
        if (!row.moveToFirst()) return@use MomentEditorState()
        MomentEditorState(
            savedDraft = row.getString(0)?.let { MomentDraft.fromJson(JSONObject(it)) },
            attempt = row.getString(1)?.let { MomentAttempt.fromJson(JSONObject(it)) },
        )
    }

    fun confirmed(session: Session, postId: String): Boolean = store.readableDatabase.rawQuery(
        "SELECT 1 FROM moment_publications WHERE server_id = ? AND account_id = ? AND post_id = ?",
        key(session) + postId,
    ).use { it.moveToFirst() }

    private fun write(session: Session, editor: MomentEditorState) {
        if (editor == MomentEditorState()) {
            store.writableDatabase.execSQL(
                "DELETE FROM moment_editors WHERE server_id = ? AND account_id = ?",
                key(session),
            )
        } else {
            store.writableDatabase.execSQL(
                """INSERT OR REPLACE INTO moment_editors(server_id, account_id, draft, attempt)
                   VALUES (?, ?, ?, ?)""",
                arrayOf(
                    session.serverId,
                    session.accountId,
                    editor.savedDraft?.toJson()?.toString(),
                    editor.attempt?.toJson()?.toString(),
                ),
            )
        }
    }

    /** 明确放弃或保存不同的草稿时，原发帖尝试随编辑状态一起替换。 */
    fun replaceDraft(session: Session, postId: String, draft: MomentDraft?): Boolean = store.readProjection {
        if (confirmed(session, postId)) return@readProjection false
        val editor = read(session)
        val keptAttempt = editor.attempt?.takeIf { it.draft.id == draft?.id }
        write(session, MomentEditorState(savedDraft = keptAttempt?.draft ?: draft, attempt = keptAttempt))
        draft != null
    }

    /** 冻结原样重试的内容前，处理上传期间先到的权威帖子。 */
    fun freeze(session: Session, attempt: MomentAttempt): Boolean = store.readProjection {
        if (confirmExisting(session, attempt.draft.id, attempt.sourceDraftId)) return@readProjection false
        write(session, read(session).copy(attempt = attempt))
        true
    }

    /** 确定失败后把原内容交回编辑页，已同步确认的尝试已经不在待发位置。 */
    fun release(session: Session, attempt: MomentAttempt): Boolean = store.readProjection {
        val editor = read(session)
        if (editor.attempt != attempt) return@readProjection false
        val saved = editor.savedDraft
        val restored = if (saved == null || saved.id == attempt.draft.id || saved.id == attempt.sourceDraftId) {
            attempt.draft
        } else saved
        write(session, MomentEditorState(savedDraft = restored))
        true
    }

    /** 朋友圈同步和回执按同一投影版本保存，匹配的编辑状态在同一事务完成。 */
    fun applyMoment(
        session: Session,
        value: JSONObject,
        replace: Boolean = false,
        receipt: MomentAttempt? = null,
    ) = store.readProjection {
        store.saveConfirmedProjection(session, SyncKind.Moment, value, replace = replace)
        if (value.getString("author_id") != session.accountId) return@readProjection
        val postId = value.getString("id")
        if (receipt != null) {
            confirmExisting(session, postId, receipt.sourceDraftId)
        } else {
            val editor = read(session)
            if (editor.attempt?.draft?.id == postId || editor.savedDraft?.id == postId) {
                confirmExisting(session, postId, editor.attempt?.takeIf { it.draft.id == postId }?.sourceDraftId)
            }
        }
        Unit
    }

    /** 核对已接纳的本人帖子，只消费同帖草稿或这次发帖打开时的源草稿。 */
    fun confirmExisting(session: Session, postId: String, sourceDraftId: String?): Boolean =
        store.readProjection {
            if (confirmed(session, postId)) return@readProjection true
            val post = store.entity(session, SyncKind.Moment.entity, postId)
            if (post == null || post.optBoolean("deleted") || post.getString("author_id") != session.accountId) {
                return@readProjection false
            }
            val editor = read(session)
            val attempt = editor.attempt?.takeIf { it.draft.id == postId }
            val source = if (attempt == null) sourceDraftId else attempt.sourceDraftId
            val draft = editor.savedDraft?.takeUnless { it.id == postId || it.id == source }
            val updated = MomentEditorState(savedDraft = draft, attempt = editor.attempt.takeUnless { it == attempt })
            if (updated != editor) write(session, updated)
            store.writableDatabase.execSQL(
                "INSERT INTO moment_publications(server_id, account_id, post_id) VALUES (?, ?, ?)",
                key(session) + postId,
            )
            true
        }
}
