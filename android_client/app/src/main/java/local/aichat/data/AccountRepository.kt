package local.aichat.data

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONObject

private const val ProtocolVersion = 1

/** 统一服务器身份校验、登录和缓存补收，调用由上层串行执行。 */
class AccountRepository(val local: LocalStore, private val remote: RemoteApi = RemoteApi()) {
    @Volatile
    var session: Session? = local.activeSession()
        private set

    fun cached(): CachedAccount? = session?.let(local::cache)

    fun selectServer(input: String) {
        val uri =
            try {
                URI(input.trim().trimEnd('/'))
            } catch (error: URISyntaxException) {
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
        val previous = local.session(serverId = serverId(address))
        local.address = address
        local.clearActive()
        session = previous?.copy(address = address)
        session?.let(local::saveSession)
    }

    fun login(username: String, password: String) {
        val address = local.address
        val identity = serverId(address)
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
        val signedIn =
            Session(
                serverId = identity,
                accountId = result.getJSONObject("account").getString("id"),
                address = address,
                token = result.getString("token"),
            )
        local.saveSession(signedIn)
        session = signedIn
        sync()
    }

    private fun serverId(address: String): String {
        val identity = remote.request(address = address, path = "/v1/server")
        val id = identity.opt("server_id") as? String
        require(!id.isNullOrBlank()) { "该地址未返回 AIChat 服务器信息" }
        val protocol = identity.optInt("protocol_version")
        require(protocol == ProtocolVersion) { "需要协议 $ProtocolVersion 的服务器，当前为 $protocol" }
        return id
    }

    /** 每次建立连接时校验服务器身份，并更新可选服务。 */
    fun sync() {
        val current = session ?: return
        val identity = serverId(current.address)
        if (identity != current.serverId) throw ApiException(409, "服务器身份已变化，请重新选择服务器")
        pullEvents()
        local.saveCatalog(
            current,
            remote.request(address = current.address, path = "/v1/catalog", token = current.token),
        )
    }

    fun cursor(): Long = session?.let(local::cursor) ?: 0L

    fun pullEvents() {
        val current = session ?: return
        var cursor = cursor()
        do {
            val page =
                remote.request(
                    address = current.address,
                    path = "/v1/sync?after=$cursor",
                    token = current.token,
                )
            local.applyPage(current, page)
            cursor = page.getLong("cursor")
        } while (page.getBoolean("has_more"))
    }

    /** 写操作已获确认，实时连接仍会补收暂时取不到的事件。 */
    fun pullAfterWrite() {
        try {
            pullEvents()
        } catch (_: IOException) {
            // 保留已确认的写入结果，由连接重试推进游标。
        }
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
        pullAfterWrite()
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

    fun command(path: String, method: String, body: JSONObject? = null): JSONObject =
        command(session = checkNotNull(session), path = path, method = method, body = body)

    internal fun command(session: Session, path: String, method: String, body: JSONObject? = null): JSONObject =
        remote.request(
            address = session.address,
            path = path,
            token = session.token,
            method = method,
            body = body,
        )
}
