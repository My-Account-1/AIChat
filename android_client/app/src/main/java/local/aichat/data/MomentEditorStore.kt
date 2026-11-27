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

    /** 开始重试前再次检查上传期间是否收到同帖确认。 */
    fun freeze(session: Session, attempt: MomentAttempt): Boolean = store.readProjection {
        if (confirmed(session, attempt.draft.id)) return@readProjection false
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

    /** 本人帖的同步事件、回执和单帖确认共用同一草稿结算。 */
    fun applyPublication(
        session: Session,
        value: JSONObject,
        receipt: MomentAttempt? = null,
    ) = store.readProjection {
        if (value.getString("author_id") != session.accountId) return@readProjection
        val postId = value.getString("id")
        val editor = read(session)
        val attempt = editor.attempt?.takeIf { it.draft.id == postId }
        if (receipt == null && attempt == null && editor.savedDraft?.id != postId) return@readProjection
        if (confirmed(session, postId)) return@readProjection
        val source = (attempt ?: receipt)?.sourceDraftId
        val draft = editor.savedDraft?.takeUnless { it.id == postId || it.id == source }
        val updated = MomentEditorState(savedDraft = draft, attempt = editor.attempt.takeUnless { it == attempt })
        if (updated != editor) write(session, updated)
        store.writableDatabase.execSQL(
            "INSERT INTO moment_publications(server_id, account_id, post_id) VALUES (?, ?, ?)",
            key(session) + postId,
        )
    }
}
