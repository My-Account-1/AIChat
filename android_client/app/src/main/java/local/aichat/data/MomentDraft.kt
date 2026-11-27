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

    internal fun toJson() = JSONObject()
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

    companion object {
        internal fun fromJson(value: JSONObject): MomentDraft {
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

/** 附件上传完成后的发帖内容，以及这次编辑打开时的源草稿。 */
data class MomentAttempt(val draft: MomentDraft, val sourceDraftId: String?) {
    internal fun toJson() = JSONObject()
        .put("draft", draft.toJson())
        .put("source_draft_id", sourceDraftId ?: JSONObject.NULL)

    companion object {
        internal fun fromJson(value: JSONObject) = MomentAttempt(
            draft = MomentDraft.fromJson(value.getJSONObject("draft")),
            sourceDraftId = value.optionalString("source_draft_id"),
        )
    }
}

/** 页面从同一次本地读取获得已保存草稿和当前待确认的发帖。 */
data class MomentEditorState(
    val savedDraft: MomentDraft? = null,
    val attempt: MomentAttempt? = null,
) {
    val draft get() = attempt?.draft ?: savedDraft
}
