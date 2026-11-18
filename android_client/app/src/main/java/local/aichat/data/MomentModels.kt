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
    val comments: List<MomentComment>,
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
            comments = value.getJSONArray("comments").objects {
                MomentComment(
                    id = it.getString("id"),
                    author = MomentPerson(it.getString("author_id"), it.getString("author_name")),
                    text = it.getString("text"),
                    replyTo = it.optionalString("reply_to_comment_id"),
                    mentioned = it.getJSONArray("mentioned_ids").let { ids ->
                        List(ids.length()) { index -> ids.getString(index) }
                    },
                )
            },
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
    val mentioned: List<String>,
)

private inline fun <T> JSONArray.objects(read: (JSONObject) -> T): List<T> =
    List(length()) { read(getJSONObject(it)) }
