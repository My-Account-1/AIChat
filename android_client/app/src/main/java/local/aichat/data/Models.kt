package local.aichat.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.json.JSONObject

/** 账号资料保存服务端稳定标识，名称只用于显示。 */
@Serializable
data class Profile(
    val id: String,
    val username: String,
    val nickname: String,
    val avatar: String?,
    val timezone: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("projection_seq") val projectionSeq: Long,
)

/** 地址可以变化，缓存始终按服务器和账号标识关联。 */
data class Session(
    val serverId: String,
    val accountId: String,
    val address: String,
    val id: String,
    val keyAlias: String,
)

internal data class ServerIdentity(val id: String, val instance: String)

data class CachedAccount(val profile: Profile?, val cursor: Long, val catalog: JSONObject?)
