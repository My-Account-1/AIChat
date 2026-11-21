package local.aichat.data

import org.json.JSONObject

/** 账号资料保存服务端稳定标识，名称只用于显示。 */
data class Profile(
    val id: String,
    val username: String,
    val nickname: String,
    val avatar: String?,
    val timezone: String,
) {
    companion object {
        fun from(json: JSONObject) =
            Profile(
                id = json.getString("id"),
                username = json.getString("username"),
                nickname = json.getString("nickname"),
                avatar = if (json.isNull("avatar")) null else json.getString("avatar"),
                timezone = json.getString("timezone"),
            )
    }
}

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
