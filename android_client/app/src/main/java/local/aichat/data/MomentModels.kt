package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

/** 用户侧投影已过滤角色、赞和评论链，回复保留具体原评论 ID。 */
data class MomentPost(
    val id: String,
    val seq: Long,
    val author: MomentPerson,
    val text: String,
    val createdAt: String,
    val images: List<MediaAsset>,
    val liked: Boolean,
    val likes: List<MomentPerson>,
    val likeCount: Int,
    val hasComments: Boolean,
    val audience: Set<String>?,
) {
    companion object {
        fun from(value: JSONObject) = MomentPost(
            id = value.getString("id"),
            seq = value.getLong("seq"),
            author = MomentPerson(value.getString("author_id"), value.getString("author_name")),
            text = value.getString("text"),
            createdAt = value.getString("created_at"),
            images = MediaAsset.list(value.getJSONArray("images")),
            liked = value.getBoolean("liked"),
            likes = value.getJSONArray("likes").objects {
                MomentPerson(it.getString("id"), it.getString("name"))
            },
            likeCount = value.getInt("like_count"),
            hasComments = value.getBoolean("has_comments"),
            audience = value.optJSONArray("audience")?.let { ids ->
                List(ids.length()) { ids.getString(it) }.toSet()
            },
        )
    }
}

data class MomentPerson(val id: String, val name: String)

data class MomentComment(
    val id: String,
    val author: MomentPerson,
    val text: String,
    val replyTo: String?,
    val replyAuthor: MomentPerson?,
) {
    companion object {
        fun from(value: JSONObject) = MomentComment(
            id = value.getString("id"),
            author = MomentPerson(value.getString("author_id"), value.getString("author_name")),
            text = value.getString("text"),
            replyTo = value.optionalString("reply_to_comment_id"),
            replyAuthor = value.optionalString("reply_to_author_id")?.let {
                MomentPerson(it, value.getString("reply_to_author_name"))
            },
        )
    }
}

private inline fun <T> JSONArray.objects(read: (JSONObject) -> T): List<T> =
    List(length()) { read(getJSONObject(it)) }
