package local.aichat.ui

import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 以设备的本地日期区分当天和跨日的消息。 */
internal fun messageTime(value: String, includeTime: Boolean = false): String {
    val local = OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.systemDefault())
    val today = LocalDate.now()
    val date = local.toLocalDate()
    return when {
        date == today -> local.format(DateTimeFormatter.ofPattern("HH:mm"))
        date == today.minusDays(1) -> if (includeTime) "昨天 " + local.format(DateTimeFormatter.ofPattern("HH:mm")) else "昨天"
        date in today.minusDays(6)..today -> local.format(
            DateTimeFormatter.ofPattern(if (includeTime) "EEEE HH:mm" else "EEEE", Locale.SIMPLIFIED_CHINESE),
        )
        includeTime && local.year == today.year -> local.format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))
        includeTime -> local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        local.year == today.year -> local.format(DateTimeFormatter.ofPattern("M月d日"))
        else -> local.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
    }
}

internal fun shortDate(value: String): String =
    OffsetDateTime.parse(value)
        .atZoneSameInstant(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
