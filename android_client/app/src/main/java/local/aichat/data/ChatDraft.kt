package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

/** 提及跟随正文中的位置和角色身份，草稿重开时仍可准确发送。 */
data class ChatDraft(
    val text: String = "",
    val reference: String? = null,
    val mentions: List<DraftMention> = emptyList(),
    val referencePreview: ReferencePreview? = null,
    val updatedAt: Long = 0L,
) {
    val isEmpty get() = text.isEmpty() && reference == null

    fun touched(after: Long = updatedAt): ChatDraft =
        if (isEmpty) ChatDraft() else copy(updatedAt = maxOf(System.currentTimeMillis(), after + 1))

    fun startsMention(value: String, at: Int): Boolean =
        value.getOrNull(at) == '@' && text.getOrNull(at) != '@'

    fun edit(value: String): ChatDraft {
        if (value == text) return this
        val prefix = text.commonPrefixWith(value).length
        val suffix = text.drop(prefix).commonSuffixWith(value.drop(prefix)).length
        return replace(value, prefix, text.length - suffix)
    }

    private fun replace(value: String, start: Int, end: Int): ChatDraft {
        val shift = value.length - text.length
        return copy(
            text = value,
            mentions =
                mentions.mapNotNull { mention ->
                    when {
                        mention.end <= start -> mention
                        mention.start >= end ->
                            mention.copy(start = mention.start + shift, end = mention.end + shift)
                        else -> null
                    }
                },
        )
    }

    fun mention(roleId: String, name: String, start: Int, end: Int, maxLength: Int): ChatDraft {
        val begin = if (start == end && text.getOrNull(start - 1) == '@') start - 1 else start
        val token = "@$name "
        val updated = text.replaceRange(begin, end, token)
        if (!updated.fitsTextLimit(maxLength)) return this
        val edited = replace(updated, begin, end)
        return edited.copy(
            mentions =
                edited.mentions +
                    DraftMention(
                        roleId = roleId,
                        start = begin,
                        end = begin + token.length - 1,
                    )
        )
    }

    internal fun links(): JSONObject {
        val values = mentions.map { mention ->
            JSONObject()
                .put("role_id", mention.roleId)
                .put("start", mention.start)
                .put("end", mention.end)
        }
        return JSONObject()
            .put("reference", reference ?: JSONObject.NULL)
            .put("reference_preview", referencePreview?.json() ?: JSONObject.NULL)
            .put("updated_at", updatedAt)
            .put("mentions", JSONArray(values))
    }

    companion object {
        internal fun from(text: String, links: JSONObject?): ChatDraft {
            if (links == null) return ChatDraft(text = text)
            val mentions = links.getJSONArray("mentions")
            val preview = links.optJSONObject("reference_preview")
            return ChatDraft(
                text = text,
                reference = links.optionalString("reference"),
                referencePreview = if (preview == null) null else ReferencePreview.from(preview),
                updatedAt = links.optLong("updated_at"),
                mentions =
                    List(mentions.length()) { index ->
                        val value = mentions.getJSONObject(index)
                        DraftMention(
                            roleId = value.getString("role_id"),
                            start = value.getInt("start"),
                            end = value.getInt("end"),
                        )
                    },
            )
        }
    }
}

/** 半开区间覆盖提及文本，不占用后面的普通空格。 */
data class DraftMention(val roleId: String, val start: Int, val end: Int)
