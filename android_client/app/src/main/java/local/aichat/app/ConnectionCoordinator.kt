package local.aichat.app

import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import local.aichat.data.AccountRepository
import local.aichat.data.ApiException
import local.aichat.data.ConnectionConfiguration
import local.aichat.data.Session
import local.aichat.data.SessionChanged
import local.aichat.platform.DefaultNetwork

enum class ConnectionStatus(val label: String) {
    Offline("未连接"),
    Connecting("连接中"),
    Reconnecting("重连中"),
    Connected("已连接"),
    DeviceTime("设备时间与服务器不一致"),
    LoginRequired("请重新登录"),
    Configuration("请检查服务器配置"),
}

data class ConnectionState(
    val status: ConnectionStatus = ConnectionStatus.Offline,
    val httpReady: Boolean = false,
    val httpEpoch: Long = 0,
    val typing: Set<String> = emptySet(),
)

/** 前台连接维护 HTTP 可用性、实时通道和当前会话，页面只观察结果。 */
internal class ConnectionCoordinator(
    private val scope: CoroutineScope,
    private val accounts: AccountRepository,
    private val network: DefaultNetwork,
    private val sync: suspend (Session, Long?) -> Unit,
    private val terminal: suspend (IOException, Session) -> Unit,
) {
    private val mutable = MutableStateFlow(ConnectionState())
    val state = mutable.asStateFlow()
    private var watch: Job? = null
    private var connection: Job? = null
    private var suspended = false

    fun resume() {
        watch?.cancel()
        watch = scope.launch(start = CoroutineStart.LAZY) {
            var previous = network.active
            accounts.revalidate()
            start()
            network.changes().conflate().collect { current ->
                if (current != previous) {
                    previous = current
                    stopConnection()
                    start()
                }
            }
        }
        watch?.start()
    }

    fun pause() {
        watch?.cancel()
        watch = null
        connection?.cancel()
        connection = null
        update(ConnectionStatus.Offline)
    }

    suspend fun suspendConnection() {
        suspended = true
        stopConnection()
    }

    private suspend fun stopConnection() {
        accounts.revalidate()
        connection?.cancelAndJoin()
        connection = null
        update(ConnectionStatus.Offline)
    }

    fun restart() {
        suspended = false
        start()
    }

    fun deviceTime() {
        connection?.cancel()
        connection = null
        accounts.revalidate()
        update(ConnectionStatus.DeviceTime)
        start()
    }

    fun forget() {
        connection?.cancel()
        connection = null
        update(ConnectionStatus.LoginRequired)
    }

    private fun update(
        status: ConnectionStatus,
        httpReady: Boolean = false,
        refreshed: Boolean = false,
        typing: Set<String> = emptySet(),
    ) {
        val epoch = if (refreshed) mutable.value.httpEpoch + 1 else mutable.value.httpEpoch
        mutable.value = ConnectionState(status, httpReady, epoch, typing)
    }

    fun start() {
        if (watch == null || suspended || network.active == null || connection?.isActive == true) return
        val session = accounts.session ?: return
        connection = scope.launch {
            var failures = 0
            update(ConnectionStatus.Connecting)
            while (isActive && accounts.session === session) {
                var httpReady = false
                try {
                    sync(session, null)
                    accounts.requireCurrent(session)
                    httpReady = true
                    update(
                        status = if (failures == 0) ConnectionStatus.Connecting else ConnectionStatus.Reconnecting,
                        httpReady = true,
                        refreshed = true,
                    )
                    accounts.changes(session).collect { notice ->
                        accounts.requireCurrent(session)
                        sync(session, notice.cursor)
                        accounts.requireCurrent(session)
                        failures = 0
                        update(status = ConnectionStatus.Connected, httpReady = true, typing = notice.typing.toSet())
                    }
                } catch (error: IOException) {
                    val status = when {
                        error is SessionChanged || error is ApiException && error.status == 401 ->
                            ConnectionStatus.LoginRequired
                        error is ConnectionConfiguration -> ConnectionStatus.Configuration
                        error is ApiException && error.code == "device_time" -> ConnectionStatus.DeviceTime
                        network.active == null -> ConnectionStatus.Offline
                        else -> ConnectionStatus.Reconnecting
                    }
                    if (accounts.session !== session && status != ConnectionStatus.LoginRequired) break
                    update(status, httpReady = httpReady && status == ConnectionStatus.Reconnecting)
                    if (status == ConnectionStatus.LoginRequired || status == ConnectionStatus.Configuration) {
                        terminal(error, session)
                        break
                    }
                    accounts.revalidate()
                    failures = (failures + 1).coerceAtMost(5)
                    delay(connectionRetryDelay(failures))
                }
            }
        }
    }
}

internal fun connectionRetryDelay(failures: Int): Long =
    (1000L shl failures).coerceAtMost(30_000L) + Random.nextLong(0, 700)
