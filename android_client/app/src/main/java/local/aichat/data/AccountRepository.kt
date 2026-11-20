package local.aichat.data

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val ProtocolVersion = 1

internal class SessionChanged(message: String) : IOException(message)

/** 本地会话用于读取缓存，认证请求另行取得当前地址的身份确认。 */
class AccountRepository(val local: LocalStore, private val remote: RemoteApi = RemoteApi()) {
    @Volatile
    var session: Session? = local.activeSession()
        private set

    private val networkGeneration = AtomicLong()
    private val eventsLock = Any()
    private val replaced = MutableSharedFlow<SessionChanged>(extraBufferCapacity = 1)
    internal val identityChanges = replaced.asSharedFlow()

    fun revalidate() {
        networkGeneration.incrementAndGet()
    }

    @Synchronized
    fun selectServer(input: String) {
        val address = serverAddress(input)
        val previous = local.session(serverId = serverId(address))?.takeIf { it.address == address }
        local.address = address
        local.clearActive()
        session = previous
        session?.let(local::saveSession)
    }

    @Synchronized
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
        local.saveProfile(signedIn, result.getJSONObject("account"))
        local.saveSession(signedIn)
        session = signedIn
    }

    private fun serverId(address: String): String {
        val identity = remote.request(address = address, path = "/v1/server")
        val id = identity.opt("server_id") as? String
        require(!id.isNullOrBlank()) { "该地址未返回 AIChat 服务器信息" }
        val protocol = identity.optInt("protocol_version")
        require(protocol == ProtocolVersion) { "需要协议 $ProtocolVersion 的服务器，当前为 $protocol" }
        return id
    }

    internal fun authenticate(expected: Session): Session {
        requireCurrent(expected)
        val generation = networkGeneration.get()
        val found = serverId(expected.address)
        synchronized(this) {
            requireCurrent(expected)
            if (networkGeneration.get() != generation) throw IOException("连接已变化")
            if (found != expected.serverId) {
                val failure = SessionChanged("服务器身份已变化，请重新登录")
                forgetSession(expected)
                replaced.tryEmit(failure)
                throw failure
            }
        }
        return expected
    }

    internal fun requireCurrent(expected: Session) {
        if (session !== expected) throw SessionChanged("登录状态已变化")
    }

    internal fun current(): Session = session ?: throw SessionChanged("请重新登录")

    /** 每次建立连接时确认身份，并更新可选服务。 */
    internal fun sync(current: Session) {
        pullEvents(current)
        local.saveCatalog(
            current,
            command(session = current, path = "/v1/catalog", method = "GET"),
        )
    }

    fun pullEvents(current: Session = current()) = synchronized(eventsLock) {
        var cursor = local.cursor(current)
        if (cursor == 0L) {
            val snapshot = command(session = current, path = "/v1/snapshot", method = "GET")
            local.applyPage(current, snapshot)
            cursor = snapshot.getLong("cursor")
        }
        do {
            val page =
                command(
                    session = current,
                    path = "/v1/sync?after=$cursor",
                    method = "GET",
                )
            local.applyPage(current, page)
            cursor = page.getLong("cursor")
        } while (page.getBoolean("has_more"))
    }

    /** 写操作已获确认，实时连接仍会补收暂时取不到的事件。 */
    fun pullAfterWrite(expected: Session) {
        try {
            pullEvents(expected)
        } catch (_: IOException) {
            // 保留已确认的写入结果，由连接重试推进游标。
        }
    }

    internal fun update(changes: JSONObject, expected: Session = current()) {
        command(session = expected, path = "/v1/me", method = "PATCH", body = changes)
        pullAfterWrite(expected)
    }

    fun logout() {
        val expected = current()
        command(session = expected, path = "/v1/auth/logout", method = "POST")
        forgetSession(expected)
    }

    @Synchronized
    fun forgetSession(expected: Session? = session): Boolean {
        if (session !== expected) return false
        session?.let(local::forget)
        session = null
        return true
    }

    suspend fun changes(expected: Session) = withContext(Dispatchers.IO) {
        remote.changes(authenticate(expected))
    }

    fun command(path: String, method: String, body: JSONObject? = null): JSONObject =
        command(session = current(), path = path, method = method, body = body)

    internal fun command(session: Session, path: String, method: String, body: JSONObject? = null): JSONObject {
        authenticate(session)
        val reply = remote.request(
            address = session.address,
            path = path,
            token = session.token,
            method = method,
            body = body,
        )
        requireCurrent(session)
        return reply
    }
}
