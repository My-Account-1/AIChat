package local.aichat.data

import android.icu.lang.UCharacter
import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.text.Normalizer

internal fun String.searchFold(): String =
    UCharacter.foldCase(Normalizer.normalize(this, Normalizer.Form.NFKC), true)

internal fun matchesSearchName(query: String, vararg names: String): Boolean {
    val term = query.searchFold()
    return names.any { term in it.searchFold() }
}

internal fun ChatMessage.matchesText(term: String): Boolean =
    term in text.searchFold() || links.asset?.name?.searchFold()?.contains(term) == true

/** 未命中时只读取正文和附件名，跳过其余消息字段。 */
internal fun cachedTextMatches(payload: String, term: String): Boolean =
    JsonReader(StringReader(payload)).use { reader ->
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "text" -> if (term in reader.nextString().searchFold()) return@use true
                "asset" -> if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "name") {
                            if (term in reader.nextString().searchFold()) return@use true
                        } else reader.skipValue()
                    }
                    reader.endObject()
                } else reader.skipValue()
                else -> reader.skipValue()
            }
        }
        false
    }
