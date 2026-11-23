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

    /** 使用输入法报告的原区间，重名提及仍分别关联各自的 ID。 */
    internal fun edit(changes: List<DraftEdit>): ChatDraft =
        changes.sortedByDescending(DraftEdit::start).fold(this) { draft, change ->
            draft.replace(
                value = draft.text.replaceRange(change.start, change.end, change.inserted),
                start = change.start,
                end = change.end,
            )
        }

    /** 系统直接替换文本时，保留未被替换区间中的提及。 */
    internal fun reconcileText(value: String): ChatDraft {
        val start = text.commonPrefixWith(value).length
        val suffix = text.substring(start).commonSuffixWith(value.substring(start)).length
        return replace(value, start, text.length - suffix)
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

/** 一条输入事务对应的原区间及插入正文。 */
internal data class DraftEdit(val start: Int, val end: Int, val inserted: String)
