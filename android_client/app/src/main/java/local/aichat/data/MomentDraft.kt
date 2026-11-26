package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

internal const val DEFAULT_MOMENT_PHOTO_NAME = "图片.png"
internal const val MOMENT_AUDIENCE_LIMIT = 100

internal fun Collection<String>?.isValidMomentAudience(): Boolean =
    this == null || size in 1..MOMENT_AUDIENCE_LIMIT

internal fun normalizedMediaName(raw: String?, fallback: String): String =
    raw?.takeIf(String::isNotBlank) ?: fallback

/** 图片 ID 与上传原名随草稿保留，文件位置可在选图后转入账号私有目录。 */
data class MomentPhoto(
    val id: String,
    val location: String,
    val name: String? = null,
)

/** 单个设备按服务器与账号保留一份待发布的动态。 */
data class MomentDraft(
    val id: String,
    val text: String,
    val photos: List<MomentPhoto>,
    val audience: List<String>?,
) {
    val isEmpty: Boolean
        get() = text.isBlank() && photos.isEmpty() && audience == null

    fun encode() = JSONObject()
        .put("id", id)
        .put("text", text)
        .put(
            "photos",
            JSONArray(
                photos.map { photo ->
                    JSONObject()
                        .put("id", photo.id)
                        .put("location", photo.location)
                        .apply { photo.name?.takeIf(String::isNotBlank)?.let { put("name", it) } }
                },
            ),
        )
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
                    val name = if (photo.isNull("name")) null else photo.getString("name").takeIf(String::isNotBlank)
                    MomentPhoto(
                        id = photo.getString("id"),
                        location = photo.getString("location"),
                        name = name,
                    )
                },
                audience = audience?.let { List(it.length(), it::getString) },
            )
        }
    }
}
