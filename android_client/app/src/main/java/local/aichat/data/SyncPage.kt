package local.aichat.data

import java.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject

internal val wireJson = Json { ignoreUnknownKeys = true }

/** 实时游标和当前实体投影在本地事务中一起应用。 */
@Serializable
internal data class SyncPage(
    val events: List<SyncItem>,
    val cursor: Long,
    @SerialName("has_more") val hasMore: Boolean,
    @SerialName("recent_unread") val recentUnread: List<RecoveredMessage> = emptyList(),
    @SerialName("base_settings") val baseSettings: BaseSettings? = null,
    @SerialName("character_avatars") val characterAvatars: Map<String, String> = emptyMap(),
) {
    companion object {
        fun from(value: JSONObject): SyncPage = try {
            wireJson.decodeFromString(value.toString())
        } catch (error: SerializationException) {
            throw IOException("同步响应格式不正确", error)
        }
    }
}

/** 快照重建时用部署默认值填补未显式保存的设置。 */
@Serializable
internal data class BaseSettings(
    val defaults: JsonObject,
    @SerialName("activity_limits") val activityLimits: JsonObject,
)

@Serializable
internal data class RecoveredMessage(
    val id: String,
    val seq: Long,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("sender_id") val senderId: String,
    @SerialName("sender_kind") val senderKind: String,
    @SerialName("sender_name") val senderName: String,
    val kind: String,
    val text: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("reference_id") val referenceId: String?,
    @SerialName("reference_preview") val referencePreview: JsonObject?,
    @SerialName("mentioned_ids") val mentionedIds: List<String>,
    @SerialName("nudge_target_id") val nudgeTargetId: String?,
    val asset: JsonObject?,
) {
    fun payload() = JSONObject(wireJson.encodeToString(serializer(), this))
}

@Serializable
internal data class SyncItem(
    val seq: Long,
    val kind: SyncKind,
    @SerialName("entity_id") val id: String,
    val payload: JsonObject,
)

@Serializable
internal enum class SyncKind(val entity: String) {
    @SerialName("profile.upsert") Profile("profile"),
    @SerialName("preset.deleted") PresetDeleted("preset"),
    @SerialName("conversation.hidden") ConversationHidden("conversation"),
    @SerialName("contact.upsert") Contact("contact"),
    @SerialName("shared_group.upsert") SharedGroup("shared_group"),
    @SerialName("role.upsert") Role("role"),
    @SerialName("conversation.upsert") Conversation("conversation"),
    @SerialName("group.upsert") Group("group"),
    @SerialName("sticker.upsert") Sticker("sticker"),
    @SerialName("message.upsert") Message("message"),
    @SerialName("preset.upsert") Preset("preset"),
    @SerialName("moment.published") MomentPublished("moment"),
    @SerialName("moment.like") MomentLike("moment"),
    @SerialName("moment.comment") MomentComment("moment"),
    @SerialName("moment.visibility") MomentVisibility("moment"),
    @SerialName("memory.upsert") Memory("memory"),
    @SerialName("activity_limits.upsert") ActivityLimits("activity_limits"),
    @SerialName("defaults.upsert") Defaults("defaults"),
}

/** 实时通道仅通报同步位置与短暂输入状态。 */
@Serializable
internal data class LiveNotice(val type: String, val cursor: Long, val typing: List<String>) {
    companion object {
        fun decode(text: String): LiveNotice = try {
            wireJson.decodeFromString<LiveNotice>(text).also {
                if (it.type != "sync" || it.cursor < 0) throw IOException("实时事件格式不正确")
            }
        } catch (error: SerializationException) {
            throw IOException("实时事件格式不正确", error)
        }
    }
}
