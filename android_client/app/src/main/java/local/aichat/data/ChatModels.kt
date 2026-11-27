package local.aichat.data

import org.json.JSONArray
import org.json.JSONObject

/** 名称配置与用户备注分离，联系停用保留私聊入口。 */
data class Friend(
    val id: String,
    val conversationId: String,
    val config: JSONObject,
    val remark: String,
    val state: String,
    val addedAt: String,
) {
    val nickname: String
        get() = config.getString("nickname")

    val displayName: String
        get() = remark.ifBlank { nickname }

    fun matchesName(term: String, groupName: String = ""): Boolean =
        matchesSearchName(term, displayName, nickname, groupName)

    val avatar: String?
        get() = if (config.isNull("avatar")) null else config.getString("avatar")

    companion object {
        fun from(value: JSONObject) =
            Friend(
                id = value.getString("id"),
                conversationId = value.getString("conversation_id"),
                config = value.getJSONObject("config"),
                remark = value.getString("remark"),
                state = value.getString("state"),
                addedAt = value.getString("added_at"),
            )
    }
}

data class ChatSummary(
    val id: String,
    val roleId: String?,
    val state: String,
    val unread: Int,
    val readSeq: Long,
    val lastSeq: Long,
    val lastText: String,
    val lastAt: String,
    val type: String = "private",
    val replyFailures: List<ReplyFailure> = emptyList(),
    val lastSenderId: String? = null,
    val lastSenderName: String? = null,
) {
    companion object {
        fun from(value: JSONObject) =
            ChatSummary(
                id = value.getString("id"),
                roleId = value.optionalString("role_id"),
                state = value.getString("state"),
                unread = value.getInt("unread"),
                readSeq = value.getLong("read_seq"),
                lastSeq = value.getLong("last_seq"),
                lastText = value.getString("last_text"),
                lastAt = value.getString("last_at"),
                type = value.getString("type"),
                lastSenderId = value.optionalString("last_sender_id"),
                lastSenderName = value.optionalString("last_sender_name"),
                replyFailures = value.optJSONArray("reply_failures")?.let { rows ->
                    (0 until rows.length()).map { index ->
                        val row = rows.getJSONObject(index)
                        ReplyFailure(
                            roleId = row.getString("role_id"),
                            name = row.getString("name"),
                            text = row.getString("error"),
                            failureId = row.optionalString("failure_id"),
                        )
                    }
                }.orEmpty(),
            )
    }
}

data class ReplyFailure(val roleId: String, val name: String, val text: String, val failureId: String?)

data class ChatMessage(
    val id: String,
    val conversationId: String,
    val seq: Long,
    val senderKind: String,
    val senderName: String,
    val text: String,
    val createdAt: String,
    val status: String = "sent",
    val senderId: String = "",
    val links: MessageLinks = MessageLinks(),
    val membershipId: String? = null,
    val originalDraft: ChatDraft? = null,
) {
    companion object {
        fun from(value: JSONObject) =
            ChatMessage(
                id = value.getString("id"),
                conversationId = value.getString("conversation_id"),
                seq = value.getLong("seq"),
                senderKind = value.getString("sender_kind"),
                senderName = value.getString("sender_name"),
                text = value.getString("text"),
                createdAt = value.getString("created_at"),
                senderId = value.getString("sender_id"),
                links = MessageLinks.from(value),
            )
    }
}

/** 当前可读会话的代次及历史截止位置，供缓存、搜索与会话列表共用。 */
data class HistoryAccess(val state: String, val generation: String? = null, val cutoff: Long? = null) {
    val canSend get() = state == "active" && cutoff == null

    fun allows(sequence: Long): Boolean = cutoff == null || sequence <= cutoff

    companion object {
        internal fun role(state: String): HistoryAccess? = HistoryAccess(state).takeUnless { state == "revoked" }

        internal fun personalGroup(state: String): HistoryAccess? =
            HistoryAccess(state).takeUnless { state == "dissolved" }

        internal fun sharedGroup(state: String, membership: String, cutoff: Long?) =
            HistoryAccess(state = state, generation = membership, cutoff = cutoff)
    }
}

data class CharacterPreset(val id: String, val config: JSONObject)

/** 服务端投影与本地草稿、待发送记录分别读取。 */
data class ChatData(
    val snapshotEpoch: Long = 0,
    val friends: List<Friend> = emptyList(),
    val conversations: List<ChatSummary> = emptyList(),
    val messagesByConversation: Map<String, List<ChatMessage>> = emptyMap(),
    val recentDeliveries: Map<String, Set<String>> = emptyMap(),
    val presets: List<CharacterPreset> = emptyList(),
    val drafts: Map<String, ChatDraft> = emptyMap(),
    val outbox: List<ChatMessage> = emptyList(),
    val defaults: JSONObject = JSONObject(),
    val activityLimits: JSONObject = JSONObject(),
    val catalog: JSONObject = JSONObject(),
    val groups: List<GroupInfo> = emptyList(),
    val stickers: List<MediaAsset> = emptyList(),
    val moments: List<MomentPost> = emptyList(),
    val contacts: List<HumanContact> = emptyList(),
    val sharedGroups: List<SharedGroup> = emptyList(),
    val memoryRevisions: Map<String, Long> = emptyMap(),
) {
    private val remarks by lazy {
        friends.associate { it.id to it.remark } + contacts.associate { it.id to it.remark }
    }

    fun displayName(id: String, fallback: String): String = remarks[id].orEmpty().ifBlank { fallback }

    val messageTextLimit get() = catalog.optJSONObject("text_limits")?.getInt("message") ?: Int.MAX_VALUE
    val momentTextLimit: Int? get() = catalog.optJSONObject("text_limits")?.getInt("moment")
    internal val momentPublishLimits by lazy {
        catalog.optJSONObject("moment_publish_limits")?.let(MomentPublishLimits::from)
    }

    val historyAccess: Map<String, HistoryAccess> by lazy {
        buildMap {
            for (friend in friends) {
                HistoryAccess.role(friend.state)?.let { put(friend.conversationId, it) }
            }
            for (group in groups) {
                HistoryAccess.personalGroup(group.state)?.let { put(group.id, it) }
            }
            for (contact in contacts) {
                val conversation = contact.conversationId ?: continue
                contact.historyAccess?.let { put(conversation, it) }
            }
            for (group in sharedGroups) {
                put(group.id, HistoryAccess.sharedGroup(group.state, group.membershipId, group.cutoff))
            }
        }
    }

    val visibleConversations: List<ChatSummary>
        get() = conversations.filter { it.id in historyAccess }
}

internal fun JSONObject.optionalString(name: String): String? =
    if (isNull(name)) null else getString(name)

/** 指向数据保存在待发送记录里，重试沿用原来的身份和引用 ID。 */
data class ReferencePreview(val senderId: String, val senderName: String, val text: String) {
    fun json() = JSONObject().put("sender_id", senderId).put("sender_name", senderName).put("text", text)

    companion object {
        fun from(value: JSONObject) = ReferencePreview(
            value.getString("sender_id"), value.getString("sender_name"), value.getString("text"),
        )

        fun from(message: ChatMessage) = ReferencePreview(
            message.senderId, message.senderName,
            message.text.ifBlank { message.links.asset?.preview.orEmpty() }.limitText(160),
        )
    }
}

data class MessageLinks(
    val mentioned: Set<String> = emptySet(),
    val reference: String? = null,
    val nudge: String? = null,
    val asset: MediaAsset? = null,
    val referencePreview: ReferencePreview? = null,
) {
    fun applyTo(value: JSONObject): JSONObject =
        value
            .put("mentioned_ids", JSONArray(mentioned.toList()))
            .put("reference_id", reference ?: JSONObject.NULL)
            .put("nudge_target_id", nudge ?: JSONObject.NULL)
            .put("asset_id", asset?.id ?: JSONObject.NULL)

    fun cached(): JSONObject =
        applyTo(JSONObject()).put("asset", asset?.toJson() ?: JSONObject.NULL)
            .put("reference_preview", referencePreview?.json() ?: JSONObject.NULL)

    companion object {
        fun from(value: JSONObject): MessageLinks {
            val array = value.optJSONArray("mentioned_ids") ?: JSONArray()
            return MessageLinks(
                mentioned = (0 until array.length()).map(array::getString).toSet(),
                reference = value.optionalString("reference_id"),
                nudge = value.optionalString("nudge_target_id"),
                asset = value.optJSONObject("asset")?.let(MediaAsset::from),
                referencePreview = value.optJSONObject("reference_preview")?.let(ReferencePreview::from),
            )
        }
    }
}

data class GroupMember(val roleId: String, val nickname: String, val active: Boolean)

/** 群会话与私聊共用消息投影，群资料独立同步。 */
data class GroupInfo(
    val id: String,
    val title: String,
    val state: String,
    val userNickname: String,
    val allowAutonomy: Boolean,
    val members: List<GroupMember>,
) {
    fun groupName(friend: Friend): String =
        members
            .firstOrNull { it.roleId == friend.id }
            ?.nickname
            .orEmpty()
            .ifBlank { friend.nickname }

    fun displayName(friend: Friend): String = friend.remark.ifBlank { groupName(friend) }

    fun avatars(owner: Profile?, friends: Map<String, Friend>): List<String?> =
        listOf(owner?.avatar) +
            members
                .asSequence()
                .filter { it.active }
                .mapNotNull { friends[it.roleId] }
                .take(3)
                .map { it.avatar }
                .toList()

    companion object {
        fun from(value: JSONObject): GroupInfo {
            val members = value.getJSONArray("members")
            return GroupInfo(
                id = value.getString("id"),
                title = value.getString("title"),
                state = value.getString("state"),
                userNickname = value.getString("user_nickname"),
                allowAutonomy = value.getBoolean("allow_autonomy"),
                members =
                    (0 until members.length()).map { position ->
                        val member = members.getJSONObject(position)
                        GroupMember(
                            member.getString("role_id"),
                            member.getString("nickname"),
                            member.getBoolean("active"),
                        )
                    },
            )
        }
    }
}
