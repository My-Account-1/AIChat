package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

/** 单个设备按服务器与账号保留一份待发布的动态。 */
data class MomentDraft(
    val id: String,
    val text: String,
    val photos: List<String>,
    val audience: List<String>?,
) {
    fun encode() = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("photos", JSONArray(photos))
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
                photos = List(photos.length(), photos::getString),
                audience = audience?.let { List(it.length(), it::getString) },
            )
        }
    }
}
