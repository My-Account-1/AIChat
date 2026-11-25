package local.aichat.data

import android.content.ContentResolver
import android.content.SharedPreferences
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 从内容提供者读取原名，不猜本地临时文件名。 */
internal fun queryContentDisplayName(resolver: ContentResolver, uri: Uri): String? {
    if (uri.scheme == ContentResolver.SCHEME_FILE) return null
    return try {
        var name: String? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && !cursor.isNull(column)) {
                    name = cursor.getString(column)?.takeIf(String::isNotBlank)
                }
            }
        }
        name
    } catch (_: SecurityException) {
        null
    } catch (_: FileNotFoundException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun resolveMediaUploadName(
    resolver: ContentResolver,
    uri: Uri,
    fallback: String,
    fixedName: String? = null,
): String {
    fixedName?.takeIf(String::isNotBlank)?.let { return it }
    return normalizedMediaName(queryContentDisplayName(resolver, uri), fallback)
}

/** 最新确认的发帖 ID 与独立保留的已消费草稿 ID。 */
internal data class MomentPublication(val postId: String, val consumedDraftId: String?)

/** 已完成媒体上传、待核验 POST 结果的朋友圈精确发帖尝试。 */
internal data class MomentAttempt(
    val postId: String,
    val text: String,
    val imageIds: List<String>,
    val photoIds: List<String>,
    val audience: List<String>?,
    val sourceDraftId: String? = null,
    val photoLocations: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("post_id", postId)
        .put("text", text)
        .put("image_ids", JSONArray(imageIds))
        .put("photo_ids", JSONArray(photoIds))
        .put("audience", audience?.let(::JSONArray) ?: JSONObject.NULL)
        .put("source_draft_id", sourceDraftId ?: JSONObject.NULL)
        .put("photo_locations", JSONArray(photoLocations))

    fun toDraft(): MomentDraft = MomentDraft(
        id = postId,
        text = text,
        photos = photoIds.mapIndexed { index, photoId ->
            MomentPhoto(
                id = photoId,
                location = photoLocations.getOrNull(index).orEmpty(),
            )
        },
        audience = audience,
    )

    companion object {
        fun fromJson(value: JSONObject): MomentAttempt {
            fun strings(name: String): List<String> {
                val array = value.optJSONArray(name) ?: return emptyList()
                return List(array.length()) { array.getString(it) }
            }
            val audience = if (value.isNull("audience")) null else strings("audience")
            val sourceDraftId = if (value.has("source_draft_id")) value.optionalString("source_draft_id") else null
            return MomentAttempt(
                postId = value.getString("post_id"),
                text = value.getString("text"),
                imageIds = strings("image_ids"),
                photoIds = strings("photo_ids"),
                audience = audience,
                sourceDraftId = sourceDraftId,
                photoLocations = strings("photo_locations"),
            )
        }
    }
}

/** 发布页从同一次本地读取获得可编辑草稿、对应已发尝试和确认状态。 */
internal data class MomentEditorState(
    val draft: MomentDraft?,
    val confirmedPostId: String?,
    val draftAttempt: MomentAttempt? = null,
    val savedDraft: MomentDraft? = draft,
)

internal class MomentConfirmationFailed(
    cause: SQLiteException,
    message: String = "动态确认保存失败，请重试",
) : IOException(message, cause)

/** 朋友圈写入和互动受众通过同一账号连接，正式记录经同步更新。 */
internal class MomentsRepository(
    private val accounts: AccountRepository,
    private val media: MediaRepository,
    private val drafts: SharedPreferences,
    private val resolver: ContentResolver,
    private val draftFiles: File,
) {
    private val failedDraftWrites = mutableMapOf<String, MomentDraft?>()

    private fun draftKey(session: Session) = session.serverId + ":" + session.accountId

    private fun draftFolder(key: String): File =
        File(draftFiles, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString())

    private fun storedDraft(key: String): MomentDraft? = if (key in failedDraftWrites) failedDraftWrites[key]
        else drafts.getString(key, null)?.let(MomentDraft::decode)

    internal fun editorState(session: Session): MomentEditorState {
        val publication = accounts.local.momentPublication(session)
        val stored = synchronized(this) { storedDraft(draftKey(session)) }?.takeUnless {
            accounts.local.isMomentDraftConsumed(session, it.id)
        }
        val storedAttempt = stored?.let { accounts.local.momentAttempt(session, it.id) }
        if (storedAttempt != null) {
            return MomentEditorState(
                draft = stored,
                confirmedPostId = publication?.postId,
                draftAttempt = storedAttempt,
                savedDraft = stored,
            )
        }
        val matchedAttempt = accounts.local.activeMomentAttempt(session)?.takeIf { attempt ->
            when (stored) {
                null -> attempt.sourceDraftId == null
                else -> stored.id == attempt.sourceDraftId
            }
        }
        return if (matchedAttempt != null) {
            MomentEditorState(
                draft = matchedAttempt.toDraft(),
                confirmedPostId = publication?.postId,
                draftAttempt = matchedAttempt,
                savedDraft = stored,
            )
        } else {
            MomentEditorState(
                draft = stored,
                confirmedPostId = publication?.postId,
                draftAttempt = null,
                savedDraft = stored,
            )
        }
    }

    /** 单张图不可读取时保留文字、受众及其余图片；已上传尝试保留原图标识以便原样重试。 */
    fun saveDraft(session: Session, draft: MomentDraft?): Int {
        accounts.requireCurrent(session)
        val key = draftKey(session)
        val folder = draftFolder(key)
        val hasPersistedAttempt = draft != null && accounts.local.momentAttempt(session, draft.id) != null
        val staged = mutableListOf<File>()
        val photos = draft?.photos.orEmpty().mapNotNull { photo ->
            val uri = Uri.parse(photo.location)
            if (uri.scheme == "file") {
                photo
            } else {
                copyDraftPhoto(uri, folder)?.also(staged::add)?.let { copied ->
                    val name = resolveMediaUploadName(
                        resolver = resolver,
                        uri = uri,
                        fallback = DEFAULT_MOMENT_PHOTO_NAME,
                        fixedName = photo.name,
                    )
                    photo.copy(
                        location = Uri.fromFile(copied).toString(),
                        name = name,
                    )
                } ?: if (hasPersistedAttempt) photo else null
            }
        }
        var committed = false
        var previousDraft: MomentDraft? = null
        val replaced = try {
            accounts.commit(session) {
                try {
                    // 统一锁序：accounts -> SQLite -> MomentsRepository，避免与 refresh 的 readProjection 形成循环等待。
                    accounts.local.clearActiveMomentAttempt(session = session, exceptPostId = draft?.id) {
                        synchronized(this) {
                            val previous = storedDraft(key)
                            if (!commitDraft(key, previous, draft?.copy(photos = photos))) {
                                throw IOException("草稿保存失败")
                            }
                            previousDraft = previous
                            committed = true
                            previous
                        }
                    }
                } catch (error: SQLiteException) {
                    if (committed) {
                        synchronized(this) {
                            commitDraft(key, previousDraft, previousDraft)
                        }
                    }
                    throw IOException("草稿保存失败", error)
                }
            }
        } catch (error: IOException) {
            staged.forEach { it.delete() }
            throw error
        }
        deleteReplacedPhotos(folder, replaced, photos)
        return draft?.photos.orEmpty().size - photos.size
    }

    private fun commitDraft(key: String, previous: MomentDraft?, draft: MomentDraft?): Boolean {
        val editor = drafts.edit()
        if (draft == null) editor.remove(key) else editor.putString(key, draft.encode())
        if (!editor.commit()) {
            // 偏好内存值可能已变化，草稿仍按最后一次成功落盘的内容读取。
            failedDraftWrites[key] = previous
            return false
        }
        failedDraftWrites.remove(key)
        return true
    }

    private fun deleteReplacedPhotos(folder: File, previous: MomentDraft?, photos: List<MomentPhoto>) {
        val retained = photos.mapTo(hashSetOf(), MomentPhoto::location)
        for (photo in previous?.photos.orEmpty()) {
            val uri = Uri.parse(photo.location)
            if (photo.location !in retained && uri.scheme == "file") {
                val file = File(checkNotNull(uri.path))
                if (file.parentFile == folder) file.delete()
            }
        }
    }

    @Synchronized
    private fun clearConsumedDraft(session: Session, sourceDraftId: String) {
        val key = draftKey(session)
        val previous = storedDraft(key) ?: return
        if (previous.id == sourceDraftId && commitDraft(key, previous, null)) {
            deleteReplacedPhotos(draftFolder(key), previous, emptyList())
        }
    }

    private fun copyDraftPhoto(uri: Uri, folder: File): File? {
        var copy: File? = null
        return try {
            val source = resolver.openInputStream(uri) ?: return null
            source.use {
                folder.mkdirs()
                val destination = File.createTempFile("photo-", ".img", folder)
                copy = destination
                destination.outputStream().use(source::copyTo)
                destination
            }
        } catch (_: IOException) {
            copy?.delete()
            null
        } catch (_: SecurityException) {
            copy?.delete()
            null
        }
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

    /** 在当前投影基线与会话锁内复核本人权威动态，补写精确确认并消费对应源草稿。 */
    internal suspend fun settlePublished(
        session: Session,
        id: String,
        sourceDraftId: String? = null,
    ): Boolean {
        val scope = accounts.projectionScope(session)
        return accounts.commitProjection(scope) {
            val attemptSourceDraftId = accounts.local.momentAttempt(session, id)?.sourceDraftId
            val effectiveSourceDraftId = synchronized(this) {
                storedDraft(draftKey(session))?.id?.takeIf { it == id || it == attemptSourceDraftId }
                    ?: sourceDraftId
                    ?: attemptSourceDraftId
            }
            val settled = try {
                accounts.local.settleSyncedMomentPublication(session, id, effectiveSourceDraftId)
            } catch (error: SQLiteException) {
                throw MomentConfirmationFailed(error)
            }
            if (settled) {
                effectiveSourceDraftId?.let { clearConsumedDraft(session, it) }
            }
            settled
        }
    }

    suspend fun publish(
        session: Session,
        id: String,
        text: String,
        audience: Set<String>?,
        images: List<Pair<String, () -> MediaInput>>,
        sourceDraftId: String? = null,
        wasDispatched: Boolean = false,
        onPostDispatched: (MomentAttempt) -> Unit = {},
        onPostRejected: () -> Unit = {},
        photoLocations: List<String> = emptyList(),
    ) {
        val scope = accounts.projectionScope(session)
        val (alreadyPublished, persistedAttempt) = accounts.commitProjection(scope) {
            if (accounts.local.isMomentPublished(session, id)) {
                true to null
            } else {
                false to accounts.local.momentAttempt(session, id)
            }
        }
        if (alreadyPublished) return
        val alreadyDispatched = wasDispatched || persistedAttempt != null
        if ((alreadyDispatched || sourceDraftId == id) && settlePublished(session, id, sourceDraftId)) return
        val requestedAudience = audience?.sorted()
        val requestedPhotoIds = images.map { it.first }
        val attemptToSend = if (persistedAttempt != null) {
            if (
                persistedAttempt.text != text ||
                persistedAttempt.audience != requestedAudience ||
                persistedAttempt.photoIds != requestedPhotoIds
            ) {
                throw IllegalArgumentException("原发送内容已变化，请按原内容重试")
            }
            persistedAttempt
        } else {
            val attachments = images.map { (key, open) ->
                val assetId = UUID.nameUUIDFromBytes("$id:$key".toByteArray()).toString()
                media.upload(kind = "image", input = open(), id = assetId, uploader = session).id
            }
            MomentAttempt(
                postId = id,
                text = text,
                imageIds = attachments,
                photoIds = requestedPhotoIds,
                audience = requestedAudience,
                sourceDraftId = sourceDraftId,
                photoLocations = photoLocations,
            ).also { fresh ->
                try {
                    accounts.commitProjection(scope) {
                        accounts.local.saveMomentAttempt(session, fresh)
                    }
                } catch (error: SQLiteException) {
                    throw MomentConfirmationFailed(error, "发布状态保存失败，请重试")
                }
            }
        }
        onPostDispatched(attemptToSend)
        var effectiveSourceDraftId = sourceDraftId
        try {
            accounts.projectionCommand(
                scope = scope,
                path = "/v1/moments",
                method = "POST",
                body = JSONObject()
                    .put("id", attemptToSend.postId)
                    .put("text", attemptToSend.text)
                    .put("image_ids", JSONArray(attemptToSend.imageIds))
                    .put("audience", attemptToSend.audience?.let(::JSONArray) ?: JSONObject.NULL),
            ) { receipt ->
                // 恢复的编辑页可能先保存了本次发布的草稿，或仍保留改稿前的源草稿。
                val attemptSourceDraftId = attemptToSend.sourceDraftId
                effectiveSourceDraftId = synchronized(this) {
                    storedDraft(draftKey(session))?.id?.takeIf { it == id || it == attemptSourceDraftId }
                        ?: sourceDraftId
                        ?: attemptSourceDraftId
                }
                try {
                    accounts.local.confirmMomentPublication(
                        session, receipt, effectiveSourceDraftId, advanceLatest = !alreadyDispatched,
                    )
                } catch (error: SQLiteException) {
                    throw MomentConfirmationFailed(error)
                }
                effectiveSourceDraftId?.let { clearConsumedDraft(session, it) }
            }
        } catch (error: ApiException) {
            // 服务器先查同 ID 的原帖，再校验受众；泛用错误和附件错误不能证明旧帖未提交。
            val rejectedAfterLookup = error.status == 400 && error.message == "部分角色已不是有效好友"
            val rejectedFirstPost = !alreadyDispatched && error.status == 400 &&
                (error.message == "请输入内容或添加图片" || error.message == "朋友圈附件需为图片")
            if (rejectedAfterLookup || rejectedFirstPost) {
                try {
                    accounts.commitProjection(scope) {
                        accounts.local.clearMomentAttempt(session, id)
                    }
                    onPostRejected()
                } catch (_: SQLiteException) {
                    Unit
                } catch (_: SessionChanged) {
                    Unit
                } catch (_: ProjectionChanged) {
                    Unit
                }
            }
            throw error
        }
    }

    suspend fun like(session: Session, postId: String, liked: Boolean) {
        write(
            scope = accounts.projectionScope(session),
            path = "/v1/moments/$postId/like", method = "PUT", body = JSONObject().put("liked", liked),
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
        return (0 until ids.length()).map(ids::getString).toSet()
    }
}
