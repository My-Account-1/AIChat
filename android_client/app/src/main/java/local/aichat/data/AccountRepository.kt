package local.aichat.data

import android.database.sqlite.SQLiteException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import retrofit2.Response

private const val ProtocolVersion = 1
private const val SignedSessionCapability = "device-signature-v1"

internal class SessionChanged(message: String) : IOException(message)
internal class ProjectionChanged : IOException("服务器数据已恢复，请重试")
internal class ConnectionConfiguration(message: String) : IOException(message)
internal class DeviceCredentialLost : IOException("本机登录凭据已失效，请重新登录")

/** 页面使用账号实例保留发起操作时的登录身份。 */
class AccountScope internal constructor(
    internal val session: Session,
    internal val id: String = UUID.randomUUID().toString(),
)

internal data class RequestFailure(val session: Session, val epoch: Long, val error: IOException)
/** 在同一个登录会话内区分恢复前后的数据。 */
internal data class ProjectionScope(val session: Session, val baseline: Long)

/** 维护本地会话、已确认的服务端作用域与同步游标。 */
class AccountRepository(val local: LocalStore, private val remote: RemoteApi = RemoteApi()) {
    internal sealed interface RestoreResult {
        data class Restored(val session: Session) : RestoreResult
        data object SignedOut : RestoreResult
        data object Superseded : RestoreResult
    }

    private enum class SessionOwnership { Pending, Restored, TakenOver }

    @Volatile
    var session: Session? = null
        private set

    private val networkGeneration = AtomicLong()
    private var selection = 0L
    private var activeSelections = 0
    private var ownership = SessionOwnership.Pending
    private data class Verified(val session: Session, val generation: Long, val server: ServerIdentity)
    @Volatile
    private var verified: Verified? = null
    private val eventsLock = Mutex()
    private var baseline = 0L
    private val momentRevision = MutableStateFlow(0L)
    internal val momentChanges = momentRevision.asStateFlow()

    internal fun momentFeedChanged() {
        momentRevision.update { it + 1 }
    }
    private val replaced = MutableSharedFlow<SessionChanged>(extraBufferCapacity = 1)
    internal val identityChanges = replaced.asSharedFlow()
    private val failures = MutableSharedFlow<RequestFailure>(extraBufferCapacity = 64)
    internal val requestFailures = failures.asSharedFlow()
    internal val requestEpoch get() = networkGeneration.get()

    fun revalidate() {
        networkGeneration.incrementAndGet()
    }

    /** 仅在尚未被显式登录、选服或注销接管时读取持久会话指针并提交一次。 */
    internal fun restoreSession(): RestoreResult {
        val attempt = synchronized(this) {
            if (activeSelections > 0) return RestoreResult.Superseded
            when (ownership) {
                SessionOwnership.TakenOver -> return RestoreResult.Superseded
                SessionOwnership.Restored ->
                    return session?.let(RestoreResult::Restored) ?: RestoreResult.SignedOut
                SessionOwnership.Pending -> selection
            }
        }
        val loaded = local.activeSession()
        return synchronized(this) {
            if (ownership != SessionOwnership.Pending || activeSelections > 0 || selection != attempt) {
                return RestoreResult.Superseded
            }
            session = loaded
            verified = null
            ownership = SessionOwnership.Restored
            if (loaded != null) RestoreResult.Restored(loaded) else RestoreResult.SignedOut
        }
    }

    suspend fun selectServer(input: String) {
        val address = serverAddress(input)
        val attempt = synchronized(this) {
            activeSelections++
            ++selection
        }
        try {
            val server = identify(address)
            synchronized(this) {
                checkSelection(attempt)
                val previous = local.selectConnection(address = address, serverId = server.id)
                session = previous
                verified = previous?.let { Verified(it, networkGeneration.get(), server) }
                ownership = SessionOwnership.TakenOver
            }
        } finally {
            synchronized(this) { activeSelections-- }
        }
    }

    suspend fun login(username: String, password: String) {
        val (address, attempt) = synchronized(this) {
            val address = local.address
            activeSelections++
            address to ++selection
        }
        try {
            val server = identify(address)
            val generation = networkGeneration.get()
            val alias = "aichat.device.${UUID.randomUUID()}"
            try {
                val credentials = AccountLogin(
                    username = username.trim(),
                    password = password,
                    deviceId = local.deviceId,
                    serverId = server.id,
                    instance = server.instance,
                    publicKey = DeviceKeys.create(alias),
                )
                val result = remote.http.request(address = address, api = AccountHttp::class.java) {
                    login(credentials)
                }
                if (result.serverId != server.id) {
                    throw SessionChanged("服务器身份已变化，请重新连接")
                }
                val signedIn = Session(
                    serverId = server.id,
                    accountId = result.account.id,
                    address = address,
                    id = result.sessionId,
                    keyAlias = alias,
                )
                synchronized(this) {
                    checkSelection(attempt)
                    val previous = local.saveSession(session = signedIn, profile = result.account)
                    session = signedIn
                    verified = Verified(signedIn, generation, server)
                    ownership = SessionOwnership.TakenOver
                    previous?.let { DeviceKeys.delete(it.keyAlias) }
                }
            } finally {
                if (session?.keyAlias != alias) DeviceKeys.delete(alias)
            }
        } finally {
            synchronized(this) { activeSelections-- }
        }
    }

    private fun checkSelection(attempt: Long) {
        if (selection != attempt) throw SessionChanged("登录操作已变化")
    }

    private suspend fun identify(address: String): ServerIdentity {
        val identity = remote.http.request(
            address = address,
            api = ServerHttp::class.java,
            request = { identify() },
        )
        val id = identity.id
        if (id.isNullOrBlank()) throw ConnectionConfiguration("该地址未返回 AIChat 服务器信息")
        val protocol = identity.protocolVersion ?: 0
        if (protocol != ProtocolVersion) {
            throw ConnectionConfiguration("需要协议 $ProtocolVersion 的服务器，当前为 $protocol")
        }
        val instance = identity.instance
        if (instance.isNullOrBlank() || SignedSessionCapability !in identity.capabilities.orEmpty()) {
            throw ConnectionConfiguration("服务器需要安装与当前客户端配套的版本")
        }
        return ServerIdentity(id = id, instance = instance)
    }

    internal suspend fun authenticate(expected: Session, fresh: Boolean = false): ServerIdentity {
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

    internal suspend fun <T> authenticated(expected: Session, request: suspend (ServerIdentity) -> T): T {
        val epoch = requestEpoch
        try {
            val reply = try {
                request(authenticate(expected))
            } catch (error: ApiException) {
                if (!error.canResign || requestEpoch != epoch) throw error
                request(authenticate(expected, fresh = error.code == "server_instance"))
            }
            requireCurrent(expected)
            return reply
        } catch (error: IOException) {
            if (error.connectionFailure()) failures.emit(RequestFailure(expected, epoch, error))
            throw error
        }
    }

    internal fun requireCurrent(expected: Session) {
        if (session !== expected) throw SessionChanged("登录状态已变化")
    }

    internal fun current(): Session = session ?: throw SessionChanged("请重新登录")

    /** 服务目录与聊天增量分别刷新。 */
    internal suspend fun refreshCatalog(current: Session) {
        val catalog = command(session = current, path = "/v1/catalog", method = "GET")
        commit(current) { local.saveCatalog(current, catalog) }
    }

    suspend fun pullEvents(current: Session = current()) = eventsLock.withLock {
        var cursor = local.cursor(current)
        suspend fun snapshot(recoverUnread: Boolean): Long {
            val page = command(session = current, api = AccountHttp::class.java) { proof ->
                snapshot(proof = proof, recoverUnread = recoverUnread.takeIf { it })
            }
            applyPage(current, page, replace = true)
            return page.cursor
        }
        if (cursor == 0L) {
            cursor = snapshot(recoverUnread = false)
        }
        while (true) {
            val page = try {
                command(session = current, api = AccountHttp::class.java) { proof ->
                    sync(proof = proof, after = cursor)
                }
            } catch (error: ApiException) {
                if (error.code != "snapshot_required") throw error
                cursor = snapshot(recoverUnread = true)
                continue
            }
            applyPage(current, page)
            cursor = page.cursor
            if (!page.hasMore) break
        }
    }

    private fun applyPage(expected: Session, page: SyncPage, replace: Boolean = false) =
        commit(expected) {
            if (local.applyPage(expected, page, replace)) baseline++
            if (replace || page.events.any { it.kind.entity == "moment" }) momentFeedChanged()
        }

    @Synchronized
    internal fun projectionScope(expected: Session): ProjectionScope {
        requireCurrent(expected)
        return ProjectionScope(expected, baseline)
    }

    private fun requireProjection(scope: ProjectionScope) {
        if (projectionScope(scope.session) != scope) throw ProjectionChanged()
    }

    /** 网络请求与其本地回执共享数据基线，同步可在等待响应时继续。 */
    internal suspend fun projectionCommand(
        scope: ProjectionScope,
        path: String,
        method: String,
        body: JSONObject? = null,
        apply: (JSONObject) -> Unit,
    ): JSONObject = projectionResponse(
        scope = scope,
        request = { server ->
            remote.request(
                address = scope.session.address,
                path = path,
                method = method,
                body = body,
                session = scope.session,
                server = server,
            )
        },
        apply = apply,
    )

    /** 类型化回执沿用发起请求时的投影基线。 */
    internal suspend fun <Api : Any, T : Any> projectionCommand(
        scope: ProjectionScope,
        api: Class<Api>,
        request: suspend Api.(SignedHttpRequest) -> Response<T>,
        apply: (T) -> Unit,
    ): T = projectionResponse(
        scope = scope,
        request = { server -> requestWithProof(scope.session, server, api, request) },
        apply = apply,
    )

    /** JSON 与文件请求共用数据基线，过期响应的成功与失败均由当前投影裁决。 */
    internal suspend fun <T> projectionResponse(
        scope: ProjectionScope,
        request: suspend (ServerIdentity) -> T,
        apply: (T) -> Unit,
    ): T {
        val session = scope.session
        val result = try {
            authenticated(session) { server ->
                requireProjection(scope)
                request(server)
            }
        } catch (error: IOException) {
            commitProjection(scope) { throw error }
        }
        commitProjection(scope) { apply(result) }
        return result
    }

    /** 同步先应用已读取的快照，后续回执再合入当前投影。 */
    internal suspend fun <T> commitProjection(scope: ProjectionScope, write: () -> T): T =
        eventsLock.withLock {
            commit(scope.session) {
                requireProjection(scope)
                write()
            }
        }

    /** 连接变更与旧请求的本地提交共用同一个会话检查。 */
    @Synchronized
    internal fun <T> commit(expected: Session, write: () -> T): T {
        requireCurrent(expected)
        return write()
    }

    /** 写操作已获确认，实时连接仍会补收暂时取不到的事件。 */
    suspend fun pullAfterWrite(expected: Session) {
        try {
            pullEvents(expected)
        } catch (_: IOException) {
            // 保留已确认的写入结果，由连接重试推进游标。
        } catch (_: SQLiteException) {
            // 保留已确认的写入结果，由连接重试推进游标。
        }
    }

    internal suspend fun update(changes: ProfileEdit, expected: Session = current()): Profile {
        val result = projectionCommand(
            scope = projectionScope(expected),
            api = AccountHttp::class.java,
            request = { proof -> editProfile(proof = proof, changes = changes) },
            apply = { profile -> local.saveProfile(expected, profile) },
        )
        pullAfterWrite(expected)
        return result
    }

    /** 设置保存优先应用服务器确认值，再独立补收其他受影响的投影。 */
    internal suspend fun writeConfirmed(
        path: String,
        method: String,
        kind: SyncKind,
        body: JSONObject? = null,
        expected: Session = current(),
    ): JSONObject {
        val result = projectionCommand(
            scope = projectionScope(expected),
            path = path,
            method = method,
            body = body,
        ) { local.saveConfirmedProjection(expected, kind, it) }
        pullAfterWrite(expected)
        return result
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
        selection++
        session = null
        verified = null
        if (expected != null) ownership = SessionOwnership.TakenOver
        return true
    }

    internal fun changes(expected: Session) = flow {
        val server = withContext(Dispatchers.IO) { authenticate(expected, fresh = true) }
        try {
            emitAll(remote.changes(expected, server))
        } catch (error: ApiException) {
            if (error.code != "server_instance") throw error
            val refreshed = withContext(Dispatchers.IO) { authenticate(expected, fresh = true) }
            emitAll(remote.changes(expected, refreshed))
        }
    }

    suspend fun command(path: String, method: String, body: JSONObject? = null): JSONObject =
        command(session = current(), path = path, method = method, body = body)

    internal suspend fun command(session: Session, path: String, method: String, body: JSONObject? = null): JSONObject =
        authenticated(session) { server ->
            remote.request(
                address = session.address, path = path, method = method, body = body,
                session = session, server = server,
            )
        }

    /** 类型化接口和设备实例更新共用同一次登录会话校验。 */
    internal suspend fun <Api : Any, T : Any> command(
        session: Session,
        api: Class<Api>,
        request: suspend Api.(SignedHttpRequest) -> Response<T>,
    ): T = authenticated(session) { server ->
        requestWithProof(session, server, api, request)
    }

    private suspend fun <Api : Any, T : Any> requestWithProof(
        session: Session,
        server: ServerIdentity,
        api: Class<Api>,
        request: suspend Api.(SignedHttpRequest) -> Response<T>,
    ): T = remote.http.request(address = session.address, api = api) {
        request(SignedHttpRequest(session = session, server = server))
    }
}
