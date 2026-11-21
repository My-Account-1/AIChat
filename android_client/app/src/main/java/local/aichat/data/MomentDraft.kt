package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

/** 图片 ID 随草稿保留，文件位置可在选图后转入账号私有目录。 */
data class MomentPhoto(val id: String, val location: String)

/** 单个设备按服务器与账号保留一份待发布的动态。 */
data class MomentDraft(
    val id: String,
    val text: String,
    val photos: List<MomentPhoto>,
    val audience: List<String>?,
) {
    fun encode() = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("photos", JSONArray(photos.map { JSONObject().put("id", it.id).put("location", it.location) }))
        .put("audience", audience?.let { JSONArray(it) } ?: JSONObject.NULL)
        .toString()

    companion object {
        fun decode(raw: String): MomentDraft {
            val value = JSONObject(raw)
            val photos = value.getJSONArray("photos")
            val audience = value.optJSONArray("audience")
            return MomentDraft(
                id = value.getString("id"),
                text = value.getString("text"),
                photos = List(photos.length()) { index ->
                    val photo = photos.getJSONObject(index)
                    MomentPhoto(id = photo.getString("id"), location = photo.getString("location"))
                },
                audience = audience?.let { List(it.length(), it::getString) },
            )
        }
    }
}
