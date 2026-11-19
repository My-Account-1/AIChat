package local.aichat.data

import android.content.SharedPreferences
import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 朋友圈写入和互动受众通过同一账号连接，正式记录经同步更新。 */
internal class MomentsRepository(
    private val accounts: AccountRepository,
    private val media: MediaRepository,
    private val drafts: SharedPreferences,
) {
    private fun draftKey(session: Session) = session.serverId + ":" + session.accountId

    fun draft(session: Session): MomentDraft? =
        drafts.getString(draftKey(session), null)?.let(MomentDraft::decode)

    fun saveDraft(session: Session, draft: MomentDraft?) {
        val key = draftKey(session)
        val editor = drafts.edit()
        if (draft == null) editor.remove(key) else editor.putString(key, draft.encode())
        if (!editor.commit()) throw IOException("草稿保存失败")
    }

    fun clearPublishedDraft(session: Session) {
        drafts.edit().remove(draftKey(session)).apply()
    }

    private fun write(path: String, method: String, body: JSONObject) {
        accounts.command(path = path, method = method, body = body)
        accounts.pullAfterWrite()
    }

    fun publish(id: String, text: String, audience: Set<String>?, images: List<Pair<String, () -> MediaInput>>) {
        val attachments = images.map { (key, open) ->
            val assetId = UUID.nameUUIDFromBytes("$id:$key".toByteArray()).toString()
            media.upload(kind = "image", input = open(), id = assetId).id
        }
        write(
            path = "/v1/moments",
            method = "POST",
            body = JSONObject()
                .put("id", id)
                .put("text", text)
                .put("image_ids", JSONArray(attachments))
                .put("audience", audience?.let { JSONArray(it.toList()) } ?: JSONObject.NULL),
        )
    }

    fun like(postId: String, liked: Boolean) {
        write("/v1/moments/$postId/like", "PUT", JSONObject().put("liked", liked))
    }

    fun comment(postId: String, id: String, text: String, replyTo: String?, mentions: Set<String>) {
        write(
            path = "/v1/moments/$postId/comments",
            method = "POST",
            body = JSONObject()
                .put("id", id)
                .put("text", text)
                .put("reply_to_comment_id", replyTo ?: JSONObject.NULL)
                .put("mentioned_ids", JSONArray(mentions.toList())),
        )
    }

    fun mentionable(postId: String): Set<String> {
        val ids = accounts.command("/v1/moments/$postId/mentionable", "GET").getJSONArray("role_ids")
        return (0 until ids.length()).map(ids::getString).toSet()
    }
}
