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
    val sequence: Long,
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

    /** 每个有新消息的会话提供一个候选，导航根据当前打开的会话选择提醒。 */
    fun candidates(
        previous: ChatData, chat: ChatData, accountId: String, settings: AlertSettings,
    ): List<MessageAlert> =
        chat.visibleConversations.mapNotNull { summary ->
            if (summary.state != "active" || summary.id in settings.muted) return@mapNotNull null
            val current = chat.messagesByConversation[summary.id].orEmpty()
            val before = previous.messagesByConversation[summary.id].orEmpty()
            if (current === before) return@mapNotNull null
            // 本地发送回执可先于其他会话补收，只比较对方消息的位置。
            val after = before.asReversed().firstOrNull { it.senderId != accountId }?.seq ?: 0L
            val message = current.asReversed().asSequence()
                .takeWhile { it.seq > maxOf(after, summary.readSeq) }
                .firstOrNull { it.senderId != accountId } ?: return@mapNotNull null
            val title = when (summary.type) {
                "human" -> chat.contacts.firstOrNull { it.conversationId == summary.id && !it.stopped }?.displayName
                "group" -> chat.groups.firstOrNull { it.id == summary.id }?.title
                "shared" -> chat.sharedGroups.firstOrNull { it.id == summary.id && it.active }?.title
                else -> chat.friends.firstOrNull { it.id == summary.roleId }?.displayName
            } ?: return@mapNotNull null
            val text = if (!settings.preview) "收到新消息" else message.text.ifBlank {
                when (message.links.asset?.kind) {
                    "image" -> "[图片]"
                    "voice" -> "[语音]"
                    "file" -> "[文件]"
                    "sticker" -> "[表情]"
                    else -> "收到新消息"
                }
            }
            MessageAlert(
                messageId = message.id,
                sequence = message.seq,
                conversationId = summary.id,
                roleId = summary.roleId,
                title = if (settings.preview) title else "AIChat",
                text = text,
            )
        }.sortedByDescending(MessageAlert::sequence)
}
