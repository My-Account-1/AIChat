package local.aichat.data

import org.json.JSONObject

/** 只解码变更的实体，保持独立会话的历史列表与其他页面的数据引用。 */
internal class ChatProjection(private val store: LocalStore) {
    private var identity: Pair<String, String>? = null
    private var revision = 0L
    private var chat = ChatData()

    fun read(session: Session?): ChatData {
        val account = session?.let { it.serverId to it.accountId }
        if (identity != account) {
            identity = account
            revision = 0
            chat = ChatData()
        }
        if (session == null) return chat

        val changes = store.changes(session, revision)
        val byKind = changes.groupBy { it.kind }
        fun delta(kind: String) = byKind[kind].orEmpty()
        chat = chat.copy(
            friends = merge(chat.friends, delta("role"), Friend::id, Friend::from),
            contacts = merge(chat.contacts, delta("contact"), HumanContact::id, HumanContact::from),
            conversations = merge(chat.conversations, delta("conversation"), ChatSummary::id, ChatSummary::from),
            messagesByConversation = mergeMessages(chat.messagesByConversation, delta("message")),
            presets = merge(chat.presets, delta("preset"), CharacterPreset::id) {
                CharacterPreset(it.getString("id"), it.getJSONObject("config"))
            },
            drafts = store.drafts(session),
            outbox = store.outbox(session),
            defaults = delta("defaults").lastOrNull()?.value ?: chat.defaults,
            activityLimits = delta("activity_limits").lastOrNull()?.value ?: chat.activityLimits,
            catalog = store.cache(session).catalog ?: chat.catalog,
            groups = merge(chat.groups, delta("group"), GroupInfo::id, GroupInfo::from),
            sharedGroups = merge(chat.sharedGroups, delta("shared_group"), SharedGroup::id, SharedGroup::from),
            stickers = merge(chat.stickers, delta("sticker"), MediaAsset::id, MediaAsset::from),
            moments = if ("moment" in byKind) {
                merge(chat.moments, delta("moment"), MomentPost::id, MomentPost::from)
                    .sortedByDescending(MomentPost::seq)
            } else {
                chat.moments
            },
        )
        revision = changes.lastOrNull()?.revision ?: revision
        return chat
    }

    private fun mergeMessages(
        current: Map<String, List<ChatMessage>>,
        changes: List<LocalStore.EntityChange>,
    ): Map<String, List<ChatMessage>> {
        if (changes.isEmpty()) return current
        val result = current.toMutableMap()
        val messages = changes.map { ChatMessage.from(checkNotNull(it.value)) }
        for ((conversation, delta) in messages.groupBy(ChatMessage::conversationId)) {
            val previous = current[conversation].orEmpty()
            val ordered = delta.sortedBy(ChatMessage::seq)
            result[conversation] = if (previous.isEmpty() || previous.last().seq < ordered.first().seq) {
                previous + ordered
            } else {
                // 旧消息的媒体状态补收时按原序号替换。
                val byId = previous.associateBy(ChatMessage::id).toMutableMap()
                ordered.associateByTo(byId, ChatMessage::id)
                byId.values.sortedBy(ChatMessage::seq)
            }
        }
        return result
    }

    private fun <T> merge(
        current: List<T>,
        changes: List<LocalStore.EntityChange>,
        id: (T) -> String,
        decode: (JSONObject) -> T,
    ): List<T> {
        if (changes.isEmpty()) return current
        val result = current.associateBy(id).toMutableMap()
        for (change in changes) {
            val value = change.value
            if (value == null) result.remove(change.id) else result[change.id] = decode(value)
        }
        return result.values.toList()
    }
}
