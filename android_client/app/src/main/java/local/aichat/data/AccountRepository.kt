package local.aichat.data

import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val ProtocolVersion = 1
private const val SignedSessionCapability = "device-signature-v1"

internal class SessionChanged(message: String) : IOException(message)
internal class ConnectionConfiguration(message: String) : IOException(message)

/** 维护本地会话、已确认的服务端作用域与同步游标。 */
class AccountRepository(val local: LocalStore, private val remote: RemoteApi = RemoteApi()) {
    @Volatile
    var session: Session? = local.activeSession()
        private set

    private val networkGeneration = AtomicLong()
    private data class Verified(val session: Session, val generation: Long, val server: ServerIdentity)
    @Volatile
    private var verified: Verified? = null
    private val eventsLock = Any()
    private val replaced = MutableSharedFlow<SessionChanged>(extraBufferCapacity = 1)
    internal val identityChanges = replaced.asSharedFlow()

    fun revalidate() {
        networkGeneration.incrementAndGet()
    }

    @Synchronized
    fun selectServer(input: String) {
        val address = serverAddress(input)
        val server = identify(address)
        val previous = local.session(serverId = server.id)?.takeIf { it.address == address }
        local.address = address
        local.clearActive()
        session = previous
        previous?.let(local::saveSession)
        verified = previous?.let { Verified(it, networkGeneration.get(), server) }
    }

    @Synchronized
    fun login(username: String, password: String) {
        val address = local.address
        val server = identify(address)
        val generation = networkGeneration.get()
        val alias = "aichat.device.${UUID.randomUUID()}"
        try {
            val result =
                remote.request(
                    address = address,
                    path = "/v1/auth/login",
                    method = "POST",
                    body =
                        JSONObject()
                            .put("username", username.trim())
                            .put("password", password)
                            .put("device_id", local.deviceId)
                            .put("server_id", server.id)
                            .put("instance", server.instance)
                            .put("public_key", DeviceKeys.create(alias)),
                )
            if (result.getString("server_id") != server.id) {
                throw SessionChanged("服务器身份已变化，请重新连接")
            }
            val account = result.getJSONObject("account")
            val signedIn = Session(
                serverId = server.id,
                accountId = account.getString("id"),
                address = address,
                id = result.getString("session_id"),
                keyAlias = alias,
            )
            val previous = local.session(server.id, signedIn.accountId)
            local.saveProfile(signedIn, account)
            local.saveSession(signedIn)
            session = signedIn
            verified = Verified(signedIn, generation, server)
            previous?.let { DeviceKeys.delete(it.keyAlias) }
        } finally {
            if (session?.keyAlias != alias) DeviceKeys.delete(alias)
        }
    }

    private fun identify(address: String): ServerIdentity {
        val identity = remote.request(address = address, path = "/v1/server")
        val id = identity.optString("server_id")
        if (id.isBlank()) throw ConnectionConfiguration("该地址未返回 AIChat 服务器信息")
        val protocol = identity.optInt("protocol_version")
        if (protocol != ProtocolVersion) {
            throw ConnectionConfiguration("需要协议 $ProtocolVersion 的服务器，当前为 $protocol")
        }
        val instance = identity.optString("instance")
        val capabilities = identity.optJSONArray("capabilities")
        if (instance.isBlank() || capabilities == null ||
            (0 until capabilities.length()).none { capabilities.optString(it) == SignedSessionCapability }
        ) {
            throw ConnectionConfiguration("服务器需要安装与当前客户端配套的版本")
        }
        return ServerIdentity(id, instance)
    }

    internal fun authenticate(expected: Session, fresh: Boolean = false): ServerIdentity {
        requireCurrent(expected)
        val generation = networkGeneration.get()
        val cached = verified
        if (!fresh && cached?.session === expected && cached.generation == generation) return cached.server
        val found = identify(expected.address)
        synchronized(this) {
            requireCurrent(expected)
            if (networkGeneration.get() != generation) throw IOException("连接已变化")
            if (found.id != expected.serverId) {
                val failure = SessionChanged("服务器身份已变化，请重新登录")
                forgetSession(expected)
                replaced.tryEmit(failure)
                throw failure
            }
            verified = Verified(expected, generation, found)
        }
        return found
    }

    internal inline fun <T> authenticated(expected: Session, request: (ServerIdentity) -> T): T {
        val reply = try {
            request(authenticate(expected))
        } catch (error: ApiException) {
            if (error.code != "server_instance") throw error
            request(authenticate(expected, fresh = true))
        }
        requireCurrent(expected)
        return reply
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
        fun snapshot(): Long {
            val page = command(session = current, path = "/v1/snapshot", method = "GET")
            applyPage(current, page, replace = true)
            return page.getLong("cursor")
        }
        if (cursor == 0L) {
            cursor = snapshot()
        }
        while (true) {
            val page = try {
                command(
                    session = current,
                    path = "/v1/sync?after=$cursor",
                    method = "GET",
                )
            } catch (error: ApiException) {
                if (error.code != "snapshot_required") throw error
                cursor = snapshot()
                continue
            }
            applyPage(current, page)
            cursor = page.getLong("cursor")
            if (!page.getBoolean("has_more")) break
        }
    }

    @Synchronized
    private fun applyPage(expected: Session, page: JSONObject, replace: Boolean = false) {
        requireCurrent(expected)
        local.applyPage(expected, page, replace)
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

    @Synchronized
    fun logout(): (() -> Unit)? {
        val expected = current()
        val target = verified?.takeIf { it.session === expected }?.server
        val revocation = try {
            target?.let { remote.revocation(expected, it) }
        } catch (_: IOException) {
            null
        }
        forgetSession(expected)
        return revocation
    }

    @Synchronized
    fun forgetSession(expected: Session? = session): Boolean {
        if (session !== expected) return false
        session?.let(local::forget)
        session = null
        verified = null
        return true
    }

    suspend fun changes(expected: Session) = withContext(Dispatchers.IO) {
        remote.changes(expected, authenticate(expected, fresh = true))
    }

    fun command(path: String, method: String, body: JSONObject? = null): JSONObject =
        command(session = current(), path = path, method = method, body = body)

    internal fun command(session: Session, path: String, method: String, body: JSONObject? = null): JSONObject =
        authenticated(session) { server ->
            remote.request(
                address = session.address, path = path, method = method, body = body,
                session = session, server = server,
            )
        }
}
