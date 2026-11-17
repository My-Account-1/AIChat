package local.aichat.data

import java.net.URI
import org.json.JSONObject

/** 统一服务器身份校验、登录和缓存补收，调用由上层串行执行。 */
class AccountRepository(val local: LocalStore, private val remote: RemoteApi = RemoteApi()) {
    var session: Session? = local.activeSession()
        private set

    fun cached(): CachedAccount? = session?.let(local::cache)

    fun selectServer(input: String) {
        val uri =
            try {
                URI(input.trim().trimEnd('/'))
            } catch (error: java.net.URISyntaxException) {
                throw IllegalArgumentException("请输入完整的服务器地址", error)
            }
        require(
            uri.scheme in listOf("http", "https") &&
                uri.host != null &&
                uri.userInfo == null &&
                uri.query == null &&
                uri.fragment == null
        ) {
            "请输入完整的服务器地址"
        }
        val address = uri.toString()
        val identity = remote.request(address = address, path = "/v1/server")
        require(identity.getInt("protocol_version") == 2) { "服务器版本暂不支持" }
        val previous = local.session(serverId = identity.getString("server_id"))
        local.address = address
        local.clearActive()
        session = previous?.copy(address = address)
        session?.let(local::saveSession)
    }

    fun login(username: String, password: String) {
        val address = local.address
        val identity = remote.request(address = address, path = "/v1/server").getString("server_id")
        val result =
            remote.request(
                address = address,
                path = "/v1/auth/login",
                method = "POST",
                body =
                    JSONObject()
                        .put("username", username.trim())
                        .put("password", password)
                        .put("device_id", local.deviceId),
            )
        require(result.getString("server_id") == identity) { "服务器身份发生变化，请重新连接" }
        session =
            Session(
                serverId = identity,
                accountId = result.getJSONObject("account").getString("id"),
                address = address,
                token = result.getString("token"),
            )
        local.saveSession(session!!)
        sync()
    }

    fun sync() {
        val current = session ?: return
        val identity =
            remote.request(address = current.address, path = "/v1/server").getString("server_id")
        if (identity != current.serverId) throw ApiException(409, "服务器身份已变化，请重新选择服务器")
        do {
            val page =
                remote.request(
                    address = current.address,
                    path = "/v1/sync?after=${local.cache(current).cursor}",
                    token = current.token,
                )
            local.applyPage(current, page)
        } while (page.getBoolean("has_more"))
        local.saveCatalog(
            current,
            remote.request(address = current.address, path = "/v1/catalog", token = current.token),
        )
    }

    fun update(changes: JSONObject) {
        val current = session!!
        remote.request(
            address = current.address,
            path = "/v1/me",
            token = current.token,
            method = "PATCH",
            body = changes,
        )
        sync()
    }

    fun logout() {
        val current = session!!
        remote.request(
            address = current.address,
            path = "/v1/auth/logout",
            token = current.token,
            method = "POST",
        )
        forgetSession()
    }

    fun forgetSession() {
        session?.let(local::forget)
        session = null
    }

    fun changes() = remote.changes(session!!)

    fun command(path: String, method: String, body: JSONObject? = null): JSONObject {
        val current = session!!
        return remote.request(
            address = current.address,
            path = path,
            token = current.token,
            method = method,
            body = body,
        )
    }
}
