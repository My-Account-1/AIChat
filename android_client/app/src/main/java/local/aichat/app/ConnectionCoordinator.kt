package local.aichat.app

import android.database.sqlite.SQLiteException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import local.aichat.data.ApiException
import local.aichat.data.ConnectionConfiguration
import local.aichat.data.DeviceCredentialLost
import local.aichat.data.LiveNotice
import local.aichat.data.RequestFailure
import local.aichat.data.Session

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
    val foreground: Boolean = false,
    internal val readySession: Session? = null,
)

/** 生命周期事件串行提交，HTTP 补收与实时通道独立恢复。 */
internal class ConnectionCoordinator(
    private val scope: CoroutineScope,
    private val currentSession: () -> Session?,
    private val networkChanges: Flow<Long?>,
    private val revalidate: () -> Unit,
    private val live: (Session) -> Flow<LiveNotice>,
    private val sync: suspend (Session, Long?) -> Boolean,
    private val refreshOptions: List<suspend (Session) -> Unit>,
    private val requestFailures: Flow<RequestFailure>,
    private val requestEpoch: () -> Long,
    private val terminal: suspend (IOException, Session) -> Unit,
) {
    private sealed interface SyncDemand {
        data object Force : SyncDemand
        data class Cursor(val value: Long) : SyncDemand
    }

    /** 每个连接代次独立汇聚待同步要求，强制拉取压住普通游标，普通游标取最大值。 */
    private class PendingSync {
        private val lock = Any()
        private var pending: SyncDemand? = null
        private val signal = Channel<Unit>(Channel.CONFLATED)

        fun force() = request(SyncDemand.Force)

        fun cursor(value: Long) = request(SyncDemand.Cursor(value))

        private fun request(demand: SyncDemand) {
            synchronized(lock) {
                val previous = pending
                pending = when (previous) {
                    null -> demand
                    SyncDemand.Force -> SyncDemand.Force
                    is SyncDemand.Cursor -> when (demand) {
                        SyncDemand.Force -> SyncDemand.Force
                        is SyncDemand.Cursor -> SyncDemand.Cursor(maxOf(previous.value, demand.value))
                    }
                }
                if (previous == null) signal.trySend(Unit)
            }
        }

        private fun hasPending(): Boolean = synchronized(lock) { pending != null }

        fun poll(): SyncDemand? = synchronized(lock) {
            val next = pending
            pending = null
            if (next != null) signal.tryReceive()
            next
        }

        suspend fun await(timeoutMillis: Long?): SyncDemand {
            poll()?.let { return it }
            if (timeoutMillis == null) {
                while (true) {
                    signal.receive()
                    poll()?.let { return it }
                }
            }
            while (true) {
                val signaled = withTimeoutOrNull(timeoutMillis) {
                    while (!hasPending()) {
                        signal.receive()
                    }
                    true
                } == true
                poll()?.let { return it }
                if (!signaled) return SyncDemand.Force
            }
        }
    }

    private sealed interface Event {
        data class Foreground(val active: Boolean) : Event
        data class NetworkChanged(val watchGeneration: Long, val network: Long?) : Event
        data class Selecting(val held: Boolean, val applied: CompletableDeferred<Unit>? = null) : Event
        data object SessionRestored : Event
        data object IdentityLost : Event
        data class Ready(val session: Session, val generation: Long) : Event
        data class Live(val session: Session, val generation: Long, val typing: Set<String>) : Event
        data class RequestFailed(val failure: RequestFailure) : Event
        data class Fault(
            val session: Session,
            val error: IOException,
            val generation: Long,
            val live: Boolean = false,
        ) : Event
    }

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val mutable = MutableStateFlow(ConnectionState())
    val state = mutable.asStateFlow()

    private var watch: Job? = null
    private var watchGeneration = 0L
    private var transport: Job? = null
    private var generation = 0L
    private var foreground = false
    private var selecting = false
    private var hasNetwork = false
    private var activeNetwork: Long? = null
    private var liveReady = false
    private var syncPending: PendingSync? = null

    init {
        scope.launch {
            requestFailures.collect { events.send(Event.RequestFailed(it)) }
        }
        scope.launch {
            for (event in events) {
                when (event) {
                    is Event.Foreground -> foreground(event.active)
                    is Event.NetworkChanged -> {
                        if (foreground && event.watchGeneration == watchGeneration &&
                            (!hasNetwork || event.network != activeNetwork)
                        ) {
                            val lost = hasNetwork && activeNetwork != null && event.network == null
                            hasNetwork = true
                            activeNetwork = event.network
                            if (lost) revalidate()
                            reconnect()
                        }
                    }
                    is Event.Selecting -> {
                        selecting = event.held
                        reconnect()
                        event.applied?.complete(Unit)
                    }
                    Event.SessionRestored -> {
                        if (transport == null && foreground && !selecting &&
                            activeNetwork != null && currentSession() != null
                        ) {
                            reconnect()
                        }
                    }
                    Event.IdentityLost -> if (currentSession() == null) stop(ConnectionStatus.LoginRequired)
                    is Event.Ready -> if (currentSession() === event.session && event.generation == generation) {
                        val old = mutable.value
                        mutable.value = old.copy(
                            status = if (liveReady) ConnectionStatus.Connected else old.status,
                            httpReady = true,
                            httpEpoch = old.httpEpoch + if (old.httpReady && old.readySession === event.session) 0 else 1,
                            readySession = event.session,
                        )
                    }
                    is Event.Live -> if (currentSession() === event.session && event.generation == generation) {
                        liveReady = true
                        val old = mutable.value
                        mutable.value = old.copy(
                            status = if (old.httpReady && old.readySession === event.session) {
                                ConnectionStatus.Connected
                            } else {
                                old.status
                            },
                            typing = event.typing,
                        )
                    }
                    is Event.Fault -> fault(event)
                    is Event.RequestFailed -> {
                        val failure = event.failure
                        if (foreground && !selecting && activeNetwork != null && failure.epoch == requestEpoch() &&
                            currentSession() === failure.session
                        ) {
                            if (failure.error is DeviceCredentialLost || failure.error is ConnectionConfiguration ||
                                failure.error is ApiException && failure.error.status == 401
                            ) {
                                fault(Event.Fault(failure.session, failure.error, generation))
                            } else {
                                syncPending?.force()
                            }
                        }
                    }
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

    /** 启动阶段后台恢复出活跃会话后，单独唤起首次连接且不解除 Selecting。 */
    fun sessionRestored() { events.trySend(Event.SessionRestored) }

    fun forget() { events.trySend(Event.IdentityLost) }

    private fun foreground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        mutable.value = mutable.value.copy(foreground = active)
        watchGeneration++
        watch?.cancel()
        hasNetwork = false
        activeNetwork = null
        if (active) {
            val currentWatch = watchGeneration
            watch = scope.launch {
                networkChanges.collect { network ->
                    events.send(Event.NetworkChanged(currentWatch, network))
                }
            }
        } else {
            watch = null
            reconnect()
        }
    }

    private fun stop(status: ConnectionStatus) {
        generation++
        transport?.cancel()
        transport = null
        syncPending = null
        liveReady = false
        mutable.value = mutable.value.copy(
            status = status,
            httpReady = false,
            readySession = null,
            typing = emptySet(),
        )
    }

    private fun reconnect(status: ConnectionStatus = ConnectionStatus.Connecting) {
        val session = currentSession()
        val available = foreground && !selecting && activeNetwork != null && session != null
        stop(if (available) status else ConnectionStatus.Offline)
        if (available) {
            revalidate()
            val current = generation
            val pending = PendingSync()
            syncPending = pending
            transport = scope.launch { connect(checkNotNull(session), current, pending) }
        }
    }

    private fun fault(event: Event.Fault) {
        if (currentSession() !== event.session || event.generation != generation) return
        val error = event.error
        val status = when {
            error is ConnectionConfiguration -> ConnectionStatus.Configuration
            error is ApiException && error.code == "device_time" -> ConnectionStatus.DeviceTime
            error is DeviceCredentialLost || error is ApiException && error.status == 401 -> ConnectionStatus.LoginRequired
            activeNetwork == null -> ConnectionStatus.Offline
            else -> ConnectionStatus.Reconnecting
        }
        if (status == ConnectionStatus.LoginRequired || status == ConnectionStatus.Configuration) {
            stop(status)
            scope.launch { terminal(error, event.session) }
            return
        }
        if (event.live) liveReady = false
        val old = mutable.value
        val keepHttpReady = old.httpReady &&
            old.readySession === event.session &&
            event.live &&
            status == ConnectionStatus.Reconnecting
        mutable.value = old.copy(
            status = status,
            httpReady = keepHttpReady,
            readySession = if (keepHttpReady) old.readySession else null,
            typing = if (event.live) emptySet() else old.typing,
        )
    }

    private suspend fun connect(session: Session, current: Long, pending: PendingSync) = coroutineScope {
        val initial = CompletableDeferred<Unit>()
        val realtime = AtomicBoolean(false)
        pending.force()
        launch {
            var failures = 0
            while (isActive) {
                val demand = pending.await(if (realtime.get()) null else 5_000L)
                try {
                    val cursor = (demand as? SyncDemand.Cursor)?.value
                    val pulled = sync(session, cursor)
                    if (pulled) {
                        events.send(Event.Ready(session, current))
                        initial.complete(Unit)
                        failures = 0
                    }
                } catch (error: IOException) {
                    events.send(Event.Fault(session, error, current))
                    failures = (failures + 1).coerceAtMost(5)
                    delay(connectionRetryDelay(failures))
                    pending.force()
                } catch (error: SQLiteException) {
                    events.send(Event.Fault(session, IOException("本机同步写入失败", error), current))
                    failures = (failures + 1).coerceAtMost(5)
                    delay(connectionRetryDelay(failures))
                    pending.force()
                }
            }
        }
        for (refresh in refreshOptions) {
            launch {
                initial.await()
                var failures = 0
                while (isActive) {
                    try {
                        refresh(session)
                        break
                    } catch (_: IOException) {
                        failures = (failures + 1).coerceAtMost(5)
                        delay(connectionRetryDelay(failures))
                    } catch (_: SQLiteException) {
                        failures = (failures + 1).coerceAtMost(5)
                        delay(connectionRetryDelay(failures))
                    }
                }
            }
        }
        launch {
            initial.await()
            var failures = 0
            while (isActive) {
                try {
                    live(session).collect { notice ->
                        failures = 0
                        val recovering = !realtime.getAndSet(true)
                        if (recovering) pending.force() else pending.cursor(notice.cursor)
                        events.send(Event.Live(session, current, notice.typing.toSet()))
                    }
                } catch (error: IOException) {
                    realtime.set(false)
                    pending.force()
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
