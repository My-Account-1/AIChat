package local.aichat.data

import org.json.JSONObject

/** 同 ID 的新投影覆盖原记录，按消息位置排列。 */
internal fun mergeMessageRows(first: List<ChatMessage>, second: List<ChatMessage>): List<ChatMessage> =
    if (second.isEmpty()) first
    else if (first.isEmpty() || first.last().seq < second.first().seq) first + second
    else (first + second).associateBy(ChatMessage::id).values.sortedBy(ChatMessage::seq)

/** 只解码变更的实体，保持独立会话的历史列表与其他页面的数据引用。 */
internal class ChatProjection(private val store: LocalStore) {
    private var identity: Pair<String, String>? = null
    private var revision = 0L
    private var snapshot = 0L
    private var chat = ChatData()

    fun read(session: Session?): ChatData {
        val account = session?.let { it.serverId to it.accountId }
        val currentSnapshot = session?.let(store::snapshotVersion) ?: 0L
        if (identity != account || snapshot != currentSnapshot) {
            identity = account
            snapshot = currentSnapshot
            revision = 0
            chat = ChatData(snapshotEpoch = currentSnapshot)
        }
        if (session == null) return chat

        val through = store.lastRevision(session)
        val changes = store.changes(session, after = revision, through = through)
        val byKind = changes.groupBy { it.kind }
        fun delta(kind: String) = byKind[kind].orEmpty()
        val momentTail = store.momentFeed.tail(session)
        val momentMarkers = delta("moment_refresh")
        val momentRefresh = if (momentMarkers.isEmpty()) chat.momentFeed.refresh else {
            chat.momentFeed.refresh.toMutableMap().apply {
                for (change in momentMarkers) {
                    val marker = change.value
                    if (marker == null) remove(change.id) else put(change.id, marker.getLong("cursor"))
                }
            }
        }
        val timelines = store.changedTimelines(session, after = revision, through = through)
        val changedTimelines = timelines.associateWith { store.recentMessages(session, it) }
        val previousOutbox = chat.outbox.mapTo(hashSetOf(), ChatMessage::id)
        val recentDeliveries = chat.recentDeliveries.toMutableMap()
        for ((id, rows) in changedTimelines) {
            val known = recentDeliveries[id].orEmpty()
            val receipts = rows.filter { it.id in previousOutbox || it.id in known }
                .takeLast(8).mapTo(hashSetOf(), ChatMessage::id)
            if (receipts.isEmpty()) recentDeliveries.remove(id)
            else recentDeliveries[id] = receipts
        }
        chat = chat.copy(
            friends = merge(chat.friends, delta("role"), Friend::id, Friend::from),
            contacts = merge(chat.contacts, delta("contact"), HumanContact::id, HumanContact::from),
            conversations = merge(chat.conversations, delta("conversation"), ChatSummary::id, ChatSummary::from),
            messagesByConversation = if (timelines.isEmpty()) chat.messagesByConversation
                else chat.messagesByConversation + changedTimelines,
            recentDeliveries = recentDeliveries,
            presets = merge(chat.presets, delta("preset"), CharacterPreset::id) {
                CharacterPreset(it.getString("id"), it.getJSONObject("config"))
            },
            drafts = store.chatSubmissions.drafts(session),
            outbox = store.chatSubmissions.outbox(session),
            defaults = delta("defaults").lastOrNull()?.value ?: chat.defaults,
            activityLimits = delta("activity_limits").lastOrNull()?.value ?: chat.activityLimits,
            catalog = store.cache(session).catalog ?: chat.catalog,
            groups = merge(chat.groups, delta("group"), GroupInfo::id, GroupInfo::from),
            sharedGroups = merge(chat.sharedGroups, delta("shared_group"), SharedGroup::id, SharedGroup::from),
            memoryRevisions = if ("memory" in byKind) {
                chat.memoryRevisions + delta("memory").associate { it.id to checkNotNull(it.value).getLong("revision") }
            } else chat.memoryRevisions,
            stickers = merge(chat.stickers, delta("sticker"), MediaAsset::id, MediaAsset::from),
            momentFeed = MomentFeed(
                posts = if ("moment" in byKind) {
                    merge(chat.momentFeed.posts, delta("moment"), MomentPost::id, MomentPost::from)
                        .sortedByDescending(MomentPost::seq)
                } else chat.momentFeed.posts,
                loaded = momentTail != null,
                nextBefore = momentTail?.takeIf { it > 0 },
                refresh = momentRefresh,
            ),
        )
        revision = through
        return chat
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
