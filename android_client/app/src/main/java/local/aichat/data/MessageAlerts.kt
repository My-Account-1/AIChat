package local.aichat.data

import android.content.SharedPreferences

/** 前台提醒偏好按服务器和账号保存在当前设备。 */
data class AlertSettings(
    val preview: Boolean = true,
    val muted: Set<String> = emptySet(),
)

/** 提醒使用稳定会话身份定位页面，文本已按预览偏好生成。 */
data class MessageAlert(
    val messageId: String,
    val conversationId: String,
    val roleId: String?,
    val title: String,
    val text: String,
)

internal class MessageAlerts(private val preferences: SharedPreferences) {
    fun settings(identity: String) = AlertSettings(
        preview = preferences.getBoolean(identity + ":preview", true),
        muted = preferences.getStringSet(identity + ":muted", emptySet()).orEmpty().toSet(),
    )

    fun save(identity: String, value: AlertSettings) {
        preferences.edit()
            .putBoolean(identity + ":preview", value.preview)
            .putStringSet(identity + ":muted", value.muted)
            .apply()
    }

    /** 只提示新发布的角色消息，补收一批时选择最后一条符合条件的消息。 */
    fun latest(after: Long, chat: ChatData, settings: AlertSettings): MessageAlert? {
        for (message in chat.messages.asReversed()) {
            if (message.seq <= after) break
            if (message.senderKind != "role" || message.conversationId in settings.muted) continue
            val summary = chat.conversations.firstOrNull { it.id == message.conversationId }
            if (summary?.state != "active") continue
            val title = if (summary.roleId == null)
                chat.groups.first { it.id == message.conversationId }.title
            else chat.friends.first { it.id == summary.roleId }.displayName
            val text = if (!settings.preview) "收到新消息" else message.text.ifBlank {
                when (message.links.asset?.kind) {
                    "image" -> "[图片]"
                    "voice" -> "[语音]"
                    "file" -> "[文件]"
                    "sticker" -> "[表情]"
                    else -> "收到新消息"
                }
            }
            return MessageAlert(message.id, message.conversationId, summary.roleId, title, text)
        }
        return null
    }
}
