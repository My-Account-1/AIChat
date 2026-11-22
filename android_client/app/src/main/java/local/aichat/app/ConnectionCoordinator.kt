package local.aichat.app

import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import local.aichat.data.ApiException
import local.aichat.data.ConnectionConfiguration
import local.aichat.data.LiveNotice
import local.aichat.data.Session
import local.aichat.data.connectionFailure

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

/** 生命周期事件串行提交，HTTP 补收与实时通道独立恢复。 */
internal class ConnectionCoordinator(
    private val scope: CoroutineScope,
    private val currentSession: () -> Session?,
    private val networkHandle: () -> Long?,
    private val networkChanges: Flow<Unit>,
    private val revalidate: () -> Unit,
    private val live: (Session) -> Flow<LiveNotice>,
    private val sync: suspend (Session, Long?) -> Unit,
    private val refreshOptions: suspend (Session) -> Unit,
    private val terminal: suspend (IOException, Session) -> Unit,
) {
    private sealed interface Event {
        data class Foreground(val active: Boolean) : Event
        data object NetworkChanged : Event
        data class Selecting(val held: Boolean, val applied: CompletableDeferred<Unit>? = null) : Event
        data object IdentityLost : Event
        data class Ready(val generation: Long) : Event
        data class Live(val generation: Long, val typing: Set<String>) : Event
        data class Fault(
            val session: Session,
            val error: IOException,
            val generation: Long? = null,
            val live: Boolean = false,
        ) : Event
    }

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val mutable = MutableStateFlow(ConnectionState())
    val state = mutable.asStateFlow()

    private var watch: Job? = null
    private var transport: Job? = null
    private var generation = 0L
    private var foreground = false
    private var selecting = false
    private var activeNetwork = networkHandle()
    private var liveReady = false

    init {
        scope.launch {
            for (event in events) {
                when (event) {
                    is Event.Foreground -> foreground(event.active)
                    Event.NetworkChanged -> {
                        val current = networkHandle()
                        if (current != activeNetwork) {
                            activeNetwork = current
                            reconnect()
                        }
                    }
                    is Event.Selecting -> {
                        selecting = event.held
                        reconnect()
                        event.applied?.complete(Unit)
                    }
                    Event.IdentityLost -> if (currentSession() == null) stop(ConnectionStatus.LoginRequired)
                    is Event.Ready -> if (event.generation == generation) {
                        val old = mutable.value
                        mutable.value = old.copy(
                            status = if (liveReady) ConnectionStatus.Connected else old.status,
                            httpReady = true,
                            httpEpoch = old.httpEpoch + if (old.httpReady) 0 else 1,
                        )
                    }
                    is Event.Live -> if (event.generation == generation) {
                        liveReady = true
                        val old = mutable.value
                        mutable.value = old.copy(
                            status = if (old.httpReady) ConnectionStatus.Connected else old.status,
                            typing = event.typing,
                        )
                    }
                    is Event.Fault -> fault(event)
                }
            }
        }
    }

    fun resume() { events.trySend(Event.Foreground(true)) }

    fun pause() { events.trySend(Event.Foreground(false)) }

    suspend fun suspendConnection() {
        val applied = CompletableDeferred<Unit>()
        events.send(Event.Selecting(held = true, applied = applied))
        applied.await()
    }

    fun restart() { events.trySend(Event.Selecting(held = false)) }

    fun forget() { events.trySend(Event.IdentityLost) }

    fun report(session: Session, error: IOException) {
        if (error.connectionFailure()) events.trySend(Event.Fault(session = session, error = error))
    }

    private fun foreground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        watch?.cancel()
        watch = if (active) scope.launch {
            networkChanges.conflate().collect { events.send(Event.NetworkChanged) }
        } else null
        activeNetwork = networkHandle()
        reconnect()
    }

    private fun stop(status: ConnectionStatus) {
        generation++
        transport?.cancel()
        transport = null
        liveReady = false
        mutable.value = mutable.value.copy(status = status, httpReady = false, typing = emptySet())
    }

    private fun reconnect(status: ConnectionStatus = ConnectionStatus.Connecting) {
        val session = currentSession()
        val available = foreground && !selecting && activeNetwork != null && session != null
        stop(if (available) status else ConnectionStatus.Offline)
        if (available) {
            revalidate()
            val current = generation
            transport = scope.launch { connect(checkNotNull(session), current) }
        }
    }

    private fun fault(event: Event.Fault) {
        if (currentSession() !== event.session ||
            event.generation?.let { it != generation } == true
        ) return
        val error = event.error
        val status = when {
            error is ConnectionConfiguration -> ConnectionStatus.Configuration
            error is ApiException && error.code == "device_time" -> ConnectionStatus.DeviceTime
            error is ApiException && error.status == 401 -> ConnectionStatus.LoginRequired
            activeNetwork == null -> ConnectionStatus.Offline
            else -> ConnectionStatus.Reconnecting
        }
        if (status == ConnectionStatus.LoginRequired || status == ConnectionStatus.Configuration) {
            stop(status)
            scope.launch { terminal(error, event.session) }
            return
        }
        if (event.generation == null) {
            if (mutable.value.httpReady) reconnect(status)
            return
        }
        if (event.live) liveReady = false
        val old = mutable.value
        mutable.value = old.copy(
            status = status,
            httpReady = old.httpReady && event.live && status == ConnectionStatus.Reconnecting,
            typing = if (event.live) emptySet() else old.typing,
        )
    }

    private suspend fun connect(session: Session, current: Long) = coroutineScope {
        val initial = CompletableDeferred<Unit>()
        val hints = Channel<Long?>(Channel.CONFLATED)
        launch {
            var failures = 0
            var cursor: Long? = null
            while (isActive) {
                try {
                    sync(session, cursor)
                    events.send(Event.Ready(current))
                    initial.complete(Unit)
                    failures = 0
                    cursor = hints.receive()
                } catch (error: IOException) {
                    events.send(Event.Fault(session, error, current))
                    failures = (failures + 1).coerceAtMost(5)
                    cursor = null
                    delay(connectionRetryDelay(failures))
                }
            }
        }
        launch {
            initial.await()
            try {
                refreshOptions(session)
            } catch (error: IOException) {
                if (error is ApiException && error.status == 401) report(session, error)
            }
        }
        launch {
            initial.await()
            var failures = 0
            while (isActive) {
                try {
                    live(session).collect { notice ->
                        failures = 0
                        hints.trySend(notice.cursor)
                        events.send(Event.Live(current, notice.typing.toSet()))
                    }
                } catch (error: IOException) {
                    events.send(Event.Fault(session, error, current, live = true))
                }
                failures = (failures + 1).coerceAtMost(5)
                delay(connectionRetryDelay(failures))
            }
        }
    }
}

internal fun connectionRetryDelay(failures: Int): Long =
    (1000L shl failures).coerceAtMost(30_000L) + Random.nextLong(0, 700)
