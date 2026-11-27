package local.aichat.data

import android.content.ContentResolver
import android.database.sqlite.SQLiteException
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** 草稿保存结果记录无法读取的图片数量及是否仍有草稿。 */
internal data class DraftSaveResult(val omittedPhotos: Int, val kept: Boolean)

internal class MomentConfirmationFailed(cause: Throwable, message: String) : IOException(message, cause)

private fun ApiException.isMomentAssetUnavailable(): Boolean =
    status == 404 && code == "moment_asset_unavailable"

private fun momentAssetId(postId: String, photoId: String): String =
    UUID.nameUUIDFromBytes("$postId:$photoId".toByteArray()).toString()

/** 发帖按冻结的内容重试，编辑与确认以账号的本机事务为准。 */
internal class MomentsRepository(
    private val accounts: AccountRepository,
    private val media: MediaRepository,
    resolver: ContentResolver,
    draftFiles: File,
) {
    private val editor = accounts.local.momentEditor
    private val photos = MomentPhotos(resolver = resolver, root = draftFiles)
    private val editorFiles = Mutex()

    fun editorState(session: Session): MomentEditorState = editor.read(session)

    fun confirmed(session: Session, postId: String): Boolean = editor.confirmed(session, postId)

    suspend fun reclaimPhotos(session: Session) = editorFiles.withLock { reclaim(session) }

    private fun reclaim(session: Session) {
        try {
            photos.reclaim(session, editor.read(session))
        } catch (_: SQLiteException) {
            // 读取失败时由下一次编辑状态刷新或本地写入重试回收。
        }
    }

    /** 内容提供者失去单张图时仍保存其余内容，存储写入失败时沿用上次落盘状态。 */
    suspend fun saveDraft(session: Session, postId: String, draft: MomentDraft?): DraftSaveResult =
        editorFiles.withLock {
            try {
                accounts.requireCurrent(session)
                val attempt = editor.read(session).attempt?.takeIf { it.draft.id == postId }
                val retained = when {
                    draft == null -> null
                    attempt != null -> attempt.draft
                    else -> draft.copy(photos = draft.photos.mapNotNull { photo ->
                        try {
                            photos.retain(session, photo)
                        } catch (_: UploadSourceUnavailable) {
                            null
                        }
                    })
                }
                val kept = accounts.commit(session) {
                    editor.replaceDraft(session, postId, retained?.takeUnless(MomentDraft::isEmpty))
                }
                DraftSaveResult(
                    omittedPhotos = draft?.photos.orEmpty().size - retained?.photos.orEmpty().size,
                    kept = kept,
                )
            } catch (error: SQLiteException) {
                throw MomentConfirmationFailed(error, "草稿保存失败")
            } catch (error: IOException) {
                throw MomentConfirmationFailed(error, "草稿保存失败")
            } finally {
                reclaim(session)
            }
        }

    private suspend fun <T> updateEditor(
        scope: ProjectionScope,
        message: String = "动态确认保存失败，请重试",
        update: () -> T,
    ): T = try {
        accounts.commitProjection(scope, update)
    } catch (error: SQLiteException) {
        throw MomentConfirmationFailed(error, message)
    }

    /** 先确认是否已收录，再上传并冻结原样请求；同 ID 只使用 SQLite 中已冻结的内容。 */
    suspend fun publish(session: Session, draft: MomentDraft, sourceDraftId: String? = null) =
        editorFiles.withLock {
            val scope = accounts.projectionScope(session)
            val id = draft.id
            try {
                if (updateEditor(scope) { editor.confirmExisting(session, id, sourceDraftId) }) return@withLock
                val previous = updateEditor(scope) { editor.read(session).attempt }
                require(previous == null || previous.draft.id == id) { "请先处理待确认的动态" }
                val attempt = previous ?: prepareAttempt(scope, draft, sourceDraftId).also {
                    val frozen = updateEditor(scope, "发布状态保存失败，请重试") { editor.freeze(session, it) }
                    if (!frozen) return@withLock
                }
                postWithRecovery(scope, attempt, firstPost = previous == null)
            } finally {
                reclaim(session)
            }
        }

    private suspend fun prepareAttempt(
        scope: ProjectionScope,
        draft: MomentDraft,
        sourceDraftId: String?,
    ): MomentAttempt {
        require(draft.audience.isValidMomentAudience()) { "请选择 1 至 $MOMENT_AUDIENCE_LIMIT 位好友" }
        val privatePhotos = try {
            draft.photos.map { photos.retain(scope.session, it) }
        } catch (error: UploadSourceUnavailable) {
            throw error
        } catch (error: IOException) {
            throw MomentConfirmationFailed(error, "动态图片保存失败，请重试")
        }
        val uploaded = privatePhotos.map { photo ->
            val asset = upload(scope, draft.id, photo)
            photo.copy(name = asset.name)
        }
        return MomentAttempt(
            draft = draft.copy(text = draft.text.trim(), photos = uploaded, audience = draft.audience?.sorted()),
            sourceDraftId = sourceDraftId,
        )
    }

    private suspend fun upload(scope: ProjectionScope, postId: String, photo: MomentPhoto): MediaAsset {
        if (accounts.projectionScope(scope.session) != scope) throw ProjectionChanged()
        return media.upload(
            kind = "image",
            input = photos.input(photo),
            id = momentAssetId(postId, photo.id),
            uploader = scope.session,
        )
    }

    private suspend fun post(scope: ProjectionScope, attempt: MomentAttempt) {
        val draft = attempt.draft
        try {
            accounts.projectionCommand(
                scope = scope,
                path = "/v1/moments",
                method = "POST",
                body = JSONObject()
                    .put("id", draft.id)
                    .put("text", draft.text)
                    .put("image_ids", JSONArray(draft.photos.map { momentAssetId(draft.id, it.id) }))
                    .put("audience", draft.audience?.let(::JSONArray) ?: JSONObject.NULL),
            ) { receipt -> editor.applyMoment(session = scope.session, value = receipt, receipt = attempt) }
        } catch (error: SQLiteException) {
            throw MomentConfirmationFailed(error, "动态确认保存失败，请重试")
        }
    }

    private suspend fun postWithRecovery(scope: ProjectionScope, attempt: MomentAttempt, firstPost: Boolean) {
        try {
            post(scope, attempt)
        } catch (error: ApiException) {
            if (!error.isMomentAssetUnavailable()) {
                handlePostRejection(scope, attempt, error, firstPost)
                return
            }
            if (updateEditor(scope) { editor.confirmed(scope.session, attempt.draft.id) }) return
            val photosAvailable = try {
                for (photo in attempt.draft.photos) upload(scope, attempt.draft.id, photo)
                true
            } catch (uploadError: IOException) {
                if (updateEditor(scope) { editor.confirmed(scope.session, attempt.draft.id) }) return
                if (uploadError !is UploadSourceUnavailable) throw uploadError
                false
            }
            if (updateEditor(scope) { editor.confirmed(scope.session, attempt.draft.id) }) return
            // 缺原图时也复核一次原请求，服务端先按帖 ID 返回可能已提交的原帖。
            try {
                post(scope, attempt)
            } catch (retryError: ApiException) {
                if (photosAvailable || !retryError.isMomentAssetUnavailable()) {
                    handlePostRejection(scope, attempt, retryError, firstPost = false)
                } else {
                    val released = updateEditor(scope) { editor.release(scope.session, attempt) }
                    if (released) throw UploadSourceUnavailable("原图已不可用，请重新选择图片后再发布")
                    if (!updateEditor(scope) { editor.confirmed(scope.session, attempt.draft.id) }) throw retryError
                }
            }
        }
    }

    private suspend fun handlePostRejection(
        scope: ProjectionScope,
        attempt: MomentAttempt,
        error: ApiException,
        firstPost: Boolean,
    ) {
        val rejectedAudience = error.code == "moment_audience_limit" || error.code == "moment_audience_invalid"
        val invalidContent = firstPost && error.status == 400 &&
            (error.message == "请输入内容或添加图片" || error.message == "朋友圈附件需为图片")
        val confirmed = updateEditor(scope) {
            if (editor.confirmed(scope.session, attempt.draft.id)) {
                true
            } else {
                if (rejectedAudience || invalidContent) editor.release(scope.session, attempt)
                false
            }
        }
        if (!confirmed) throw error
    }

    private suspend fun write(
        scope: ProjectionScope,
        path: String,
        method: String,
        body: JSONObject,
        projection: (JSONObject) -> JSONObject = { it },
    ) {
        accounts.projectionCommand(scope = scope, path = path, method = method, body = body) {
            accounts.local.saveConfirmedProjection(scope.session, SyncKind.Moment, projection(it))
        }
    }

    suspend fun like(session: Session, postId: String, liked: Boolean) {
        write(
            scope = accounts.projectionScope(session),
            path = "/v1/moments/$postId/like",
            method = "PUT",
            body = JSONObject().put("liked", liked),
        )
    }

    suspend fun comment(session: Session, postId: String, id: String, text: String, replyTo: String?, mentions: Set<String>) {
        write(
            scope = accounts.projectionScope(session),
            path = "/v1/moments/$postId/comments",
            method = "POST",
            body = JSONObject()
                .put("id", id)
                .put("text", text)
                .put("reply_to_comment_id", replyTo ?: JSONObject.NULL)
                .put("mentioned_ids", JSONArray(mentions.toList())),
            projection = { it.getJSONObject("post") },
        )
    }

    suspend fun mentionable(session: Session, postId: String): Set<String> {
        val ids = accounts.command(session = session, path = "/v1/moments/$postId/mentionable", method = "GET")
            .getJSONArray("role_ids")
        return (0 until ids.length()).mapTo(mutableSetOf(), ids::getString)
    }
}
