package local.aichat.data

import android.content.ContentResolver
import android.content.SharedPreferences
import android.net.Uri
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 朋友圈写入和互动受众通过同一账号连接，正式记录经同步更新。 */
internal class MomentsRepository(
    private val accounts: AccountRepository,
    private val media: MediaRepository,
    private val drafts: SharedPreferences,
    private val resolver: ContentResolver,
    private val draftFiles: File,
) {
    private fun draftKey(session: Session) = session.serverId + ":" + session.accountId

    fun draft(session: Session): MomentDraft? =
        drafts.getString(draftKey(session), null)?.let(MomentDraft::decode)

    /** 单张图不可读取时保留文字、受众及其余图片。 */
    @Synchronized
    fun saveDraft(session: Session, draft: MomentDraft?): Int {
        val key = draftKey(session)
        val path = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString()
        val folder = File(draftFiles, path)
        val previous = draft(session)
        val staged = mutableListOf<File>()
        val photos = draft?.photos.orEmpty().mapNotNull { photo ->
            val uri = Uri.parse(photo.location)
            if (uri.scheme == "file") photo
            else copyDraftPhoto(uri, folder)?.also(staged::add)?.let {
                photo.copy(location = Uri.fromFile(it).toString())
            }
        }
        val editor = drafts.edit()
        if (draft == null) editor.remove(key) else editor.putString(key, draft.copy(photos = photos).encode())
        if (!editor.commit()) {
            staged.forEach { it.delete() }
            throw IOException("草稿保存失败")
        }
        for (photo in previous?.photos.orEmpty() - photos.toSet()) {
            val uri = Uri.parse(photo.location)
            if (uri.scheme == "file") File(checkNotNull(uri.path)).delete()
        }
        return draft?.photos.orEmpty().size - photos.size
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
        accounts.pullAfterWrite(scope.session)
    }

    suspend fun publish(
        session: Session,
        id: String,
        text: String,
        audience: Set<String>?,
        images: List<Pair<String, () -> MediaInput>>,
    ) {
        val scope = accounts.projectionScope(session)
        val attachments = images.map { (key, open) ->
            val assetId = UUID.nameUUIDFromBytes("$id:$key".toByteArray()).toString()
            media.upload(kind = "image", input = open(), id = assetId, uploader = session).id
        }
        write(
            scope = scope,
            path = "/v1/moments",
            method = "POST",
            body = JSONObject()
                .put("id", id)
                .put("text", text)
                .put("image_ids", JSONArray(attachments))
                .put("audience", audience?.let { JSONArray(it.toList()) } ?: JSONObject.NULL),
        )
        saveDraft(session, null)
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
