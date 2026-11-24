package local.aichat.data

import android.content.SharedPreferences

/** 前台提醒偏好按服务器和账号保存在当前设备。 */
data class AlertSettings(
    val preview: Boolean = true,
    val muted: Set<String> = emptySet(),
)

/** 消息身份及其来源快照用于校验通知的有效性。 */
data class MessageAlertTarget(
    val messageId: String,
    val sequence: Long,
    val conversationId: String,
    val snapshotEpoch: Long,
)

/** 提醒文本已按预览偏好生成。 */
data class MessageAlert(
    val target: MessageAlertTarget,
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
}

/** 生成、投递及清理通知时均采用当前的会话范围和未读位置。 */
internal class MessageAlertFeed(private val chat: ChatData, private val settings: AlertSettings) {
    private val conversations = chat.visibleConversations.filter {
        it.state == "active" && chat.historyAccess[it.id]?.canSend == true && it.id !in settings.muted
    }.associateBy(ChatSummary::id)

    fun accepts(target: MessageAlertTarget): Boolean {
        val summary = conversations[target.conversationId] ?: return false
        if (!unread(summary, target.sequence)) return false
        return chat.snapshotEpoch == target.snapshotEpoch ||
            chat.messagesByConversation[summary.id].orEmpty().any {
                it.id == target.messageId && it.seq == target.sequence
            }
    }

    /** 跨快照按稳定消息 ID 去重，旧快照序号可能已被复用。 */
    fun pending(previous: ChatData, waiting: List<MessageAlert>, accountId: String): List<MessageAlert> {
        val sameSnapshot = chat.snapshotEpoch == previous.snapshotEpoch
        val previousEnds = previous.conversations.associate { it.id to it.lastSeq }
        val candidates = conversations.values.mapNotNull { summary ->
            val current = chat.messagesByConversation[summary.id].orEmpty()
            val before = previous.messagesByConversation[summary.id].orEmpty()
            val previousEnd = previousEnds[summary.id] ?: 0L
            if (sameSnapshot && current === before && previousEnd == summary.lastSeq) return@mapNotNull null
            // 本地发送回执可先于其他会话补收，只比较对方消息的位置。
            val after = if (sameSnapshot) {
                before.lastOrNull { it.senderId != accountId && it.seq <= previousEnd }?.seq ?: 0L
            } else 0L
            val seen = if (sameSnapshot) emptySet() else before.mapTo(hashSetOf(), ChatMessage::id)
            val message = current.lastOrNull {
                it.senderId != accountId && it.seq > after && it.id !in seen && unread(summary, it.seq)
            } ?: return@mapNotNull null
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
                target = MessageAlertTarget(
                    messageId = message.id, sequence = message.seq,
                    conversationId = summary.id, snapshotEpoch = chat.snapshotEpoch,
                ),
                title = if (settings.preview) title else "AIChat",
                text = text,
            )
        }
        return (waiting.filter { accepts(it.target) } + candidates)
            .groupBy { it.target.conversationId }
            .values.map { batch -> batch.maxBy { it.target.sequence } }
            .sortedByDescending { it.target.sequence }
    }

    private fun unread(summary: ChatSummary, sequence: Long) =
        sequence > summary.readSeq && sequence <= summary.lastSeq
}
