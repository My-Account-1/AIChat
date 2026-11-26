package local.aichat.app

import android.app.Application
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTableLockedException
import android.os.SystemClock
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.aichat.data.*
import local.aichat.platform.DefaultNetwork
import local.aichat.platform.MessageNotifications
import org.json.JSONArray
import org.json.JSONObject

private const val STORAGE_READ_ERROR = "本机存储读取失败，请稍后重试"
private const val STORAGE_WRITE_ERROR = "本机存储写入失败，请重试"
private const val MAX_STARTUP_TRANSIENT_RETRIES = 3

/** 启动阶段本地会话恢复状态，未就绪前不开放登录或业务页。 */
enum class StartupState { Restoring, SignedOut, Restored, Failed }

/** 启动后登录或切服首刷投影的恢复状态，仅在未就绪时控制全屏恢复与手动重试。 */
enum class SessionRecoveryState { Idle, Recovering, Failed }

private fun SQLiteException.isRetryableStorageFailure(): Boolean =
    this is SQLiteFullException ||
        this is SQLiteDatabaseLockedException ||
        this is SQLiteTableLockedException

/** 恢复改变编辑器绑定的修订，普通草稿更新继续沿用原绑定。 */
data class DraftRecovery(
    val revision: Long = 0,
    val pending: Boolean = false,
    val restored: Boolean = false,
)

/** 退出结果在本次登录内跟随编辑页标识，导航重建后也能应用。 */
enum class MomentDraftExit { Saving, Closed, Failed }

/** 朋友圈评论已提交确认记录，按目标键绑定当前会话供重建后精确消费。 */
data class ConfirmedMomentComment(
    val postId: String,
    val replyTo: String?,
    val commentId: String,
) {
    val targetKey: String get() = momentCommentTargetKey(postId, replyTo)
}

internal fun momentCommentTargetKey(postId: String, replyTo: String?): String =
    postId + ":" + replyTo.orEmpty()

/** 朋友圈发帖已发起 POST 后的冻结快照，跨离页、冷启与同账号重登绑定当前物理会话。 */
data class AttemptedMomentPublish(
    val sessionId: String,
    val postId: String,
    val publicAudience: Boolean,
    val audience: List<String>,
    val text: String,
    val photoIds: List<String>,
    val imageIds: List<String> = emptyList(),
    val sourceDraftId: String? = null,
)

/** 需两步倒计时确认的破坏性操作种类。 */
enum class DestructiveAction { DissolveGroup, DissolveSharedGroup, RevokeRole }

/** 两步确认在准备中或待人工确认时的会话级生命周期状态。 */
data class PendingConfirmation(
    val intentId: String,
    val sessionId: String,
    val entryKey: String,
    val action: DestructiveAction,
    val targetId: String,
    val groupMembershipId: String? = null,
    val memberMembershipId: String? = null,
    val token: String? = null,
    val readyAtElapsedMs: Long? = null,
) {
    val isReadyDialog: Boolean get() = token != null && readyAtElapsedMs != null
}

/** 携带对象引用身份的全局错误提示，用于区分内容相同但分属不同发布的提示。 */
class ErrorNotice(val message: String)

internal fun publishErrorNotice(current: ErrorNotice?, message: String?): ErrorNotice? =
    when {
        message == null -> null
        current != null && current.message == message -> current
        else -> ErrorNotice(message)
    }

internal fun clearErrorNotice(current: ErrorNotice?, notice: ErrorNotice): ErrorNotice? =
    if (current === notice) null else current

/** 页面消费账号状态、聊天投影和当前输入提示。 */
data class AppState(
    val initialized: Boolean = false,
    val startupState: StartupState = StartupState.Restoring,
    val sessionRecovery: SessionRecoveryState = SessionRecoveryState.Idle,
    val signedIn: Boolean = false,
    val identityKey: String = "",
    val accountScope: AccountScope? = null,
    val profile: Profile? = null,
    val address: String = "",
    val busy: Boolean = false,
    val connection: ConnectionState = ConnectionState(),
    val errorNotice: ErrorNotice? = null,
    val chat: ChatData = ChatData(),
    val momentDraft: MomentDraft? = null,
    val savedMomentDraft: MomentDraft? = null,
    val momentDraftExits: Map<String, MomentDraftExit> = emptyMap(),
    val confirmedMomentId: String? = null,
    val confirmedMomentComments: Map<String, ConfirmedMomentComment> = emptyMap(),
    val attemptedMoments: Map<String, AttemptedMomentPublish> = emptyMap(),
    val settledMomentIds: Set<String> = emptySet(),
    val pendingConfirmations: Map<String, PendingConfirmation> = emptyMap(),
    val alerts: AlertSettings = AlertSettings(),
    val pendingAlerts: List<MessageAlert> = emptyList(),
    val followingConversation: String? = null,
    val draftRecoveries: Map<String, DraftRecovery> = emptyMap(),
) {
    val connected: Boolean get() = connection.httpReady
    val error: String? get() = errorNotice?.message

    internal fun withError(message: String?): AppState {
        val next = publishErrorNotice(errorNotice, message)
        return if (next === errorNotice) this else copy(errorNotice = next)
    }

    internal fun withErrorIfEmpty(message: String): AppState =
        if (errorNotice == null) withError(message) else this

    internal fun clearError(): AppState =
        if (errorNotice == null) this else copy(errorNotice = null)

    internal fun clearError(notice: ErrorNotice): AppState {
        val next = clearErrorNotice(errorNotice, notice)
        return if (next === errorNotice) this else copy(errorNotice = next)
    }

    /** 已尝试发帖与重新打开的同一份已同步草稿共用确认入口。 */
    internal fun canSettleMoment(account: AccountScope, postId: String, sourceDraftId: String?): Boolean =
        accountScope === account &&
            (attemptedMoments[postId]?.sessionId == account.session.id ||
                (sourceDraftId == postId && momentDraft?.id == postId)) &&
            chat.moments.any { it.id == postId && it.author.id == account.session.accountId }

    internal fun draftRecovery(conversationId: String): DraftRecovery =
        draftRecoveries[conversationId] ?: DraftRecovery()
}

/** 应用状态集中协调连接，业务指令由账号和聊天 Repository 承担。 */
class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val network = DefaultNetwork(application)
    internal val notifications = MessageNotifications(application, MainActivity::class.java)
    private val alerts = MessageAlerts(application.getSharedPreferences("message_alerts", Application.MODE_PRIVATE))
    private val remote = RemoteApi()
    private val accounts = AccountRepository(local = LocalStore(application), remote = remote)
    private val chats = ChatRepository(accounts = accounts)
    private val sharedGroups = SharedGroupRepository(accounts = accounts)
    private val history = chats.history
    private val memory = MemoryRepository(accounts = accounts)
    private val media = MediaRepository(
        accounts = accounts,
        directory = File(application.cacheDir, "attachments"),
        pendingDirectory = File(application.filesDir, "outbox-media"),
        remote = remote,
    )
    private val outbox = ChatOutbox(accounts = accounts, media = media)
    private val moments = MomentsRepository(
        accounts = accounts,
        media = media,
        drafts = application.getSharedPreferences("moment_drafts", Application.MODE_PRIVATE),
        resolver = application.contentResolver,
        draftFiles = File(application.filesDir, "moment-draft-photos"),
    )
    private val projection = Mutex()
    private val localWrites = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val pendingDrafts = mutableMapOf<Pair<String, String>, ChatDraft>()
    private val draftSubmissions = ChatDraftSubmissions(accounts.local)
    private val draftSelections = mutableMapOf<Pair<String, String>, Pair<String, TextRange>>()
    private val submissions = mutableMapOf<Pair<String, String>, Job>()
    private var activeConfirmationEntry: String? = null
    private var startupRestore: Job? = null
    @Volatile
    private var startupSettled = false
    private var refreshRecovery: Job? = null
    private var recoverySession: Session? = null
    private var refreshRecoveryNeeded = false
    private val mutable = MutableStateFlow(AppState())
    val state = mutable.asStateFlow()
    private val connection = ConnectionCoordinator(
        scope = viewModelScope,
        currentSession = {
            val active = accounts.session
            val current = mutable.value
            if (startupSettled && active != null && isProjectionReadyFor(current, active)) {
                active
            } else {
                null
            }
        },
        networkChanges = network.changes().map { it?.networkHandle },
        revalidate = accounts::revalidate,
        live = accounts::changes,
        sync = ::sync,
        refreshOptions = listOf(::refreshCatalog, ::refreshDefaults, ::refreshTimezone),
        requestFailures = accounts.requestFailures,
        requestEpoch = { accounts.requestEpoch },
        terminal = { error, session -> failed(error, session) },
    )
    private val readReceipts = ReadReceipts(
        scope = viewModelScope,
        accounts = accounts,
        history = history,
        connection = connection,
        access = { id -> mutable.value.chat.historyAccess[id] },
        refresh = ::refresh,
    )

    init {
        viewModelScope.launch {
            connection.state.collect { value ->
                mutable.update { it.copy(connection = value) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            outbox.deliverWhen(connection.state.map { state ->
                state.readySession?.takeIf { ready ->
                    state.httpReady && state.foreground && accounts.session === ready
                }
            }.distinctUntilChanged { left, right -> left === right })
        }
        viewModelScope.launch {
            outbox.collectChanges { session ->
                refreshOrRecover(
                    allowStorageError = accounts.session === session,
                    expected = session,
                )
            }
        }
        viewModelScope.launch {
            accounts.identityChanges.collect { error ->
                connection.forget()
                if (startupSettled) refreshOrRecover(allowStorageError = false, expected = null)
                mutable.update { it.withError(error.message) }
            }
        }
        startStartupRestore()
        viewModelScope.launch {
            for (write in localWrites) {
                try {
                    write()
                } catch (_: SQLiteException) {
                    showError(STORAGE_WRITE_ERROR)
                }
            }
        }
    }

    /** 启动恢复分两阶段：先后台读会话，再首刷投影，两阶段各自有限退避且互不重复建会话。 */
    private fun startStartupRestore() {
        if (startupSettled || startupRestore?.isActive == true) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            mutable.update { current ->
                if (current.initialized || current.startupState == StartupState.Restoring) current
                else current.copy(startupState = StartupState.Restoring)
            }
            try {
                val restored = restoreStartupSession() ?: return@launch
                refreshStartupProjection(restored)
            } finally {
                if (startupRestore === coroutineContext[Job]) startupRestore = null
            }
        }
        startupRestore = job
        job.start()
    }

    private suspend fun restoreStartupSession(): AccountRepository.RestoreResult? {
        var failures = 0
        while (true) {
            if (startupSettled) return null
            try {
                return when (val result = withContext(Dispatchers.IO) { accounts.restoreSession() }) {
                    AccountRepository.RestoreResult.Superseded -> null
                    is AccountRepository.RestoreResult.Restored,
                    AccountRepository.RestoreResult.SignedOut,
                    -> result
                }
            } catch (error: SQLiteException) {
                if (startupSettled) return null
                if (!error.isRetryableStorageFailure() || failures >= MAX_STARTUP_TRANSIENT_RETRIES) {
                    markStartupFailed()
                    return null
                }
                failures++
                delay(connectionRetryDelay(failures))
            }
        }
    }

    private suspend fun refreshStartupProjection(restored: AccountRepository.RestoreResult) {
        val expectedSession = (restored as? AccountRepository.RestoreResult.Restored)?.session
        var failures = 0
        while (true) {
            if (startupSettled || accounts.session !== expectedSession) return
            try {
                refresh()
                if (startupSettled || accounts.session !== expectedSession) return
                startupSettled = true
                if (expectedSession != null) connection.sessionRestored()
                return
            } catch (error: SQLiteException) {
                if (startupSettled || accounts.session !== expectedSession) return
                if (!error.isRetryableStorageFailure() || failures >= MAX_STARTUP_TRANSIENT_RETRIES) {
                    markStartupFailed()
                    return
                }
                failures++
                delay(connectionRetryDelay(failures))
            }
        }
    }

    private fun markStartupFailed() {
        mutable.update { current ->
            if (current.initialized || startupSettled) current
            else current.copy(startupState = StartupState.Failed)
        }
    }

    fun retryStartup() {
        if (startupSettled || mutable.value.initialized || mutable.value.startupState != StartupState.Failed) return
        startStartupRestore()
    }

    /** 仅重读当前已选会话的本地投影，不重复触发登录、切服或冷启动恢复。 */
    fun retrySessionRefresh() {
        val current = mutable.value
        if (!startupSettled || current.initialized ||
            current.sessionRecovery != SessionRecoveryState.Failed || current.busy
        ) return
        val targetSession = accounts.session
        mutable.update { state ->
            if (!startupSettled || state.initialized ||
                state.sessionRecovery != SessionRecoveryState.Failed || state.busy ||
                accounts.session !== targetSession
            ) {
                state
            } else {
                state.copy(sessionRecovery = SessionRecoveryState.Recovering).clearError()
            }
        }
        if (mutable.value.sessionRecovery != SessionRecoveryState.Recovering || accounts.session !== targetSession) return
        scheduleRefreshRecovery(targetSession = targetSession, immediate = true)
    }

    private fun isProjectionReadyFor(current: AppState, session: Session?): Boolean =
        current.initialized && current.accountScope?.session === session

    private fun cancelRefreshRecovery() {
        refreshRecoveryNeeded = false
        recoverySession = null
        refreshRecovery?.cancel()
        refreshRecovery = null
    }

    private fun showStorageErrorIfEmpty(message: String) {
        mutable.update { it.withErrorIfEmpty(message) }
    }

    /** 刷新读盘失败但登录态已变时立即移除旧账号视图，并与未就绪恢复状态同次发布。 */
    private fun clearStaleSessionProjection(
        expected: Session?,
        recovery: SessionRecoveryState? = null,
    ) {
        if (accounts.session !== expected) return
        mutable.update { current ->
            if (accounts.session !== expected) return@update current
            if (isProjectionReadyFor(current, expected)) return@update current
            val sessionChanged = current.accountScope?.session !== expected
            val nextInitialized = if (sessionChanged) {
                if (expected == null) current.initialized else false
            } else {
                current.initialized
            }
            val nextRecovery = if (!nextInitialized && startupSettled) {
                recovery ?: current.sessionRecovery
            } else {
                SessionRecoveryState.Idle
            }
            if (!sessionChanged) {
                if (current.sessionRecovery == nextRecovery) current
                else current.copy(sessionRecovery = nextRecovery)
            } else {
                current.copy(
                    initialized = nextInitialized,
                    sessionRecovery = nextRecovery,
                    signedIn = false,
                    identityKey = "",
                    accountScope = null,
                    profile = null,
                    chat = ChatData(),
                    momentDraft = null,
                    savedMomentDraft = null,
                    momentDraftExits = emptyMap(),
                    confirmedMomentId = null,
                    confirmedMomentComments = emptyMap(),
                    attemptedMoments = emptyMap(),
                    settledMomentIds = emptySet(),
                    pendingConfirmations = emptyMap(),
                    alerts = AlertSettings(),
                    pendingAlerts = emptyList(),
                    followingConversation = null,
                    draftRecoveries = emptyMap(),
                )
            }
        }
    }

    /** 将锁争用或满盘导致的刷新补救合并为单路退避；未就绪首刷采用有限重试并在停止后切入手动重试。 */
    private fun scheduleRefreshRecovery(
        targetSession: Session? = accounts.session,
        immediate: Boolean = false,
    ) {
        if (accounts.session !== targetSession) return
        val existing = refreshRecovery
        if (existing?.isActive == true) {
            if (recoverySession === targetSession) {
                refreshRecoveryNeeded = true
                return
            }
            cancelRefreshRecovery()
        }
        refreshRecoveryNeeded = true
        recoverySession = targetSession
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var failures = 0
            var backoff = !immediate
            try {
                while (refreshRecoveryNeeded) {
                    if (accounts.session !== targetSession) return@launch
                    if (backoff) {
                        val blocking = startupSettled && !isProjectionReadyFor(mutable.value, targetSession)
                        failures = if (blocking) failures + 1 else (failures + 1).coerceAtMost(5)
                        delay(connectionRetryDelay(failures))
                        if (accounts.session !== targetSession) return@launch
                    }
                    refreshRecoveryNeeded = false
                    try {
                        if (!refreshProjection(expected = targetSession)) return@launch
                        failures = 0
                        backoff = false
                    } catch (error: SQLiteException) {
                        if (!isActive || accounts.session !== targetSession) return@launch
                        val blocking = startupSettled && !isProjectionReadyFor(mutable.value, targetSession)
                        val exhausted = blocking && failures >= MAX_STARTUP_TRANSIENT_RETRIES
                        if (!error.isRetryableStorageFailure() || exhausted) {
                            if (refreshRecovery === coroutineContext[Job]) {
                                refreshRecovery = null
                                recoverySession = null
                            }
                            clearStaleSessionProjection(
                                expected = targetSession,
                                recovery = if (blocking) SessionRecoveryState.Failed else null,
                            )
                            showStorageErrorIfEmpty(STORAGE_READ_ERROR)
                            return@launch
                        }
                        clearStaleSessionProjection(
                            expected = targetSession,
                            recovery = if (blocking) SessionRecoveryState.Recovering else null,
                        )
                        backoff = true
                        refreshRecoveryNeeded = true
                    }
                }
            } finally {
                if (refreshRecovery === coroutineContext[Job]) {
                    refreshRecovery = null
                    recoverySession = null
                }
            }
        }
        refreshRecovery = job
        job.start()
    }

    /** 启动、身份变更和已确认提交后的界面刷新入口；非暂态存储错误停止重试并提示。 */
    private suspend fun refreshOrRecover(
        allowStorageError: Boolean,
        expected: Session? = accounts.session,
    ): Boolean {
        if (accounts.session !== expected) return false
        return try {
            refreshProjection(expected = expected)
        } catch (error: SQLiteException) {
            if (accounts.session !== expected) return false
            val willBlock = startupSettled && !isProjectionReadyFor(mutable.value, expected) &&
                (!mutable.value.initialized || expected != null)
            if (error.isRetryableStorageFailure()) {
                clearStaleSessionProjection(
                    expected = expected,
                    recovery = if (willBlock) SessionRecoveryState.Recovering else null,
                )
                scheduleRefreshRecovery(targetSession = expected)
            } else {
                if (recoverySession === expected || willBlock) cancelRefreshRecovery()
                clearStaleSessionProjection(
                    expected = expected,
                    recovery = if (willBlock) SessionRecoveryState.Failed else null,
                )
                if (allowStorageError || willBlock) {
                    showStorageErrorIfEmpty(STORAGE_READ_ERROR)
                }
            }
            false
        }
    }

    private fun identity(session: Session?) =
        session?.let { "${it.serverId}:${it.accountId}" }.orEmpty()

    internal fun isCurrentAccount(account: AccountScope): Boolean =
        accounts.session === account.session && mutable.value.accountScope === account

    private fun Map<String, ChatDraft>.withDraft(conversationId: String, draft: ChatDraft) =
        if (draft.isEmpty) this - conversationId else this + (conversationId to draft)

    private suspend fun refresh() {
        refreshProjection()
    }

    private suspend fun refreshProjection(expected: Session? = accounts.session): Boolean =
        projection.withLock {
            val session = accounts.session
            if (session !== expected) return@withLock false
            val (profile, address, data) =
                withContext(Dispatchers.IO) {
                    accounts.local.readProjection {
                        Triple(
                            session?.let(accounts.local::cache)?.profile,
                            accounts.local.address,
                            chats.cached(session) to session?.let(moments::editorState),
                        )
                    }
                }
            if (accounts.session !== session) return@withLock false
            val identity = identity(session)
            val unsaved = pendingDrafts.entries.fold(data.first.drafts) { current, (key, draft) ->
                if (key.first != identity) {
                    current
                } else {
                    val disk = current[key.second]
                    val retainedHidden = !draft.isEmpty && session != null &&
                        draftSubmissions.isRetainedDraft(session, key.second, draft)
                    if (retainedHidden && disk != null && disk.updatedAt > draft.updatedAt) current
                    else current.withDraft(key.second, draft)
                }
            }
            val drafts = session?.let { draftSubmissions.visible(it, unsaved) }.orEmpty()
            val queued = data.first.outbox + session?.let(draftSubmissions::recovered).orEmpty()
            val previous = mutable.value
            val projectionChanged = !isProjectionReadyFor(previous, session)
            mutable.update {
                val sameAccount = session != null && it.identityKey == identity
                val settings = if (sameAccount) it.alerts else alerts.settings(identity)
                val pending = if (connection.state.value.foreground && sameAccount && it.initialized) {
                    MessageAlertFeed(data.first, settings).pending(it.chat, it.pendingAlerts, checkNotNull(session).accountId)
                } else {
                    emptyList()
                }
                val sameSession = it.accountScope?.session === session
                val nextSettled = if (sameSession) it.settledMomentIds else emptySet()
                val baseAttempts = if (sameSession) it.attemptedMoments else emptyMap()
                val restoredAttempt = session?.let { active ->
                    data.second?.draftAttempt?.let { attempt ->
                        AttemptedMomentPublish(
                            sessionId = active.id,
                            postId = attempt.postId,
                            publicAudience = attempt.audience == null,
                            audience = attempt.audience.orEmpty(),
                            text = attempt.text,
                            photoIds = attempt.photoIds,
                            imageIds = attempt.imageIds,
                            sourceDraftId = attempt.sourceDraftId,
                        )
                    }
                }
                val nextAttempts = if (restoredAttempt != null && restoredAttempt.postId !in nextSettled) {
                    baseAttempts + (restoredAttempt.postId to restoredAttempt)
                } else {
                    baseAttempts
                }
                it.copy(
                    initialized = true,
                    startupState = if (session != null) StartupState.Restored else StartupState.SignedOut,
                    sessionRecovery = SessionRecoveryState.Idle,
                    signedIn = session != null,
                    identityKey = identity,
                    accountScope = session?.let { selected ->
                        it.accountScope?.takeIf { previous -> previous.session === selected } ?: AccountScope(selected)
                    },
                    profile = profile,
                    address = address,
                    chat = data.first.copy(drafts = drafts, outbox = queued),
                    momentDraft = data.second?.draft,
                    savedMomentDraft = data.second?.savedDraft,
                    momentDraftExits = if (sameSession) it.momentDraftExits else emptyMap(),
                    confirmedMomentId = data.second?.confirmedPostId,
                    confirmedMomentComments =
                        if (sameSession) it.confirmedMomentComments else emptyMap(),
                    attemptedMoments = nextAttempts,
                    settledMomentIds = nextSettled,
                    pendingConfirmations =
                        if (sameSession) {
                            it.pendingConfirmations.filterValues { item ->
                                isConfirmationProjectionValid(data.first, profile, item)
                            }
                        } else {
                            emptyMap()
                        },
                    alerts = settings,
                    pendingAlerts = pending,
                    followingConversation = it.followingConversation.takeIf { sameAccount },
                    draftRecoveries = if (sameSession) it.draftRecoveries else emptyMap(),
                )
            }
            if (projectionChanged && refreshRecovery !== currentCoroutineContext()[Job] && recoverySession === session) {
                cancelRefreshRecovery()
            }
            if (startupSettled && projectionChanged && session != null) {
                connection.sessionRestored()
            }
            if (!previous.initialized || previous.identityKey != identity ||
                previous.chat.conversations !== data.first.conversations ||
                previous.chat.historyAccess != data.first.historyAccess ||
                previous.chat.snapshotEpoch != data.first.snapshotEpoch
            ) {
                notifications.reconcile(identity, MessageAlertFeed(data.first, mutable.value.alerts)::accepts)
            }
            true
        }

    fun resume() {
        connection.resume()
    }

    fun pause() {
        connection.pause()
        mutable.update { it.copy(pendingAlerts = emptyList()) }
    }

    fun setPreview(enabled: Boolean) {
        val current = mutable.value
        val settings = current.alerts.copy(preview = enabled)
        alerts.save(current.identityKey, settings)
        notifications.clear()
        mutable.update { it.copy(alerts = settings, pendingAlerts = emptyList()) }
    }

    fun setMuted(conversationId: String, muted: Boolean) {
        val current = mutable.value
        val conversations = current.alerts.muted
        val settings = current.alerts.copy(muted = if (muted) conversations + conversationId else conversations - conversationId)
        alerts.save(current.identityKey, settings)
        if (muted) notifications.cancel(current.identityKey, conversationId)
        mutable.update {
            it.copy(
                alerts = settings,
                pendingAlerts = it.pendingAlerts.filterNot { alert -> muted && alert.target.conversationId == conversationId },
            )
        }
    }

    /** 发布前读取当前页面及账号状态，避免使用上次组合留下的通知候选。 */
    fun deliverAlerts(identity: String) {
        val current = mutable.value
        if (identity != current.identityKey || current.pendingAlerts.isEmpty() || !connection.state.value.foreground) return
        val feed = MessageAlertFeed(current.chat, current.alerts)
        for (notice in current.pendingAlerts) {
            if (notice.target.conversationId != current.followingConversation && feed.accepts(notice.target)) {
                notifications.post(identity, notice)
            }
        }
        mutable.update { it.copy(pendingAlerts = emptyList()) }
    }

    fun followConversation(id: String, following: Boolean) {
        mutable.update {
            if (following) it.copy(followingConversation = id)
            else if (it.followingConversation == id) it.copy(followingConversation = null)
            else it
        }
    }

    fun clearError() {
        mutable.update { it.clearError() }
    }

    fun clearError(notice: ErrorNotice) {
        mutable.update { it.clearError(notice) }
    }

    fun showError(message: String) {
        mutable.update { it.withError(message) }
    }

    internal fun importSticker(account: AccountScope, source: () -> MediaInput) =
        action(expected = account.session, block = {
            accounts.requireCurrent(account.session)
            try {
                media.upload(kind = "sticker", input = source(), uploader = account.session)
            } catch (error: UploadSourceUnavailable) {
                throw error
            } catch (error: SecurityException) {
                throw IllegalArgumentException("无法读取所选附件，请重新选择", error)
            } catch (error: FileNotFoundException) {
                throw IllegalArgumentException("找不到所选附件，请重新选择", error)
            }
        })

    internal suspend fun stickerCatalog(account: AccountScope): List<MediaAsset> =
        withContext(Dispatchers.IO) { media.stickers(session = account.session) }

    internal suspend fun assetFile(account: AccountScope, asset: MediaAsset): File =
        withContext(Dispatchers.IO) { media.file(session = account.session, asset = asset) }

    private fun submitMessage(
        session: Session,
        conversationId: String,
        onComplete: () -> Unit = {},
        submit: suspend () -> Unit,
    ) {
        val key = identity(session) to conversationId
        val previous = submissions[key]
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                submit()
            } finally {
                onComplete()
            }
        }
        submissions[key] = job
        job.invokeOnCompletion {
            onComplete()
            viewModelScope.launch {
                if (submissions[key] === job) submissions.remove(key)
            }
        }
        job.start()
    }

    private fun canSendInConversation(
        account: AccountScope,
        conversationId: String,
        membershipId: String?,
    ): Boolean {
        if (!isCurrentAccount(account)) return false
        val current = mutable.value
        if (!current.initialized || !current.signedIn || current.accountScope !== account) return false
        val access = current.chat.historyAccess[conversationId] ?: return false
        return access.canSend && access.generation == membershipId
    }

    internal fun queueMedia(
        account: AccountScope,
        conversationId: String,
        membershipId: String?,
        kind: String,
        source: () -> MediaInput,
        settled: (Boolean) -> Unit,
        cleanup: () -> Unit = {},
    ) {
        val cleaned = AtomicBoolean(false)
        fun cleanupOnce() {
            if (cleaned.compareAndSet(false, true)) cleanup()
        }
        val settledOnce = AtomicBoolean(false)
        fun finish(saved: Boolean) {
            if (settledOnce.compareAndSet(false, true)) settled(saved)
        }
        if (!canSendInConversation(account, conversationId, membershipId)) {
            cleanupOnce()
            finish(false)
            return
        }
        val session = account.session
        submitMessage(
            session = session,
            conversationId = conversationId,
            onComplete = {
                cleanupOnce()
                finish(false)
            },
        ) {
            var saved = false
            try {
                if (!canSendInConversation(account, conversationId, membershipId)) return@submitMessage
                val enqueued = withContext(Dispatchers.IO) {
                    outbox.enqueueMedia(
                        session = session,
                        conversation = conversationId,
                        membership = membershipId,
                        kind = kind,
                        input = source,
                        access = { active -> chats.cached(active).historyAccess[conversationId] },
                    )
                }
                if (enqueued) {
                    saved = true
                    outbox.requestDelivery()
                    refreshOrRecover(allowStorageError = isCurrentAccount(account))
                }
            } catch (error: IllegalArgumentException) {
                if (isCurrentAccount(account)) showError(error.message ?: "无法读取附件")
            } catch (_: SecurityException) {
                if (isCurrentAccount(account)) showError("无法读取所选附件，请重新选择")
            } catch (_: FileNotFoundException) {
                if (isCurrentAccount(account)) showError("找不到所选附件，请重新选择")
            } catch (_: IOException) {
                if (isCurrentAccount(account)) showError("附件未存入发件箱，请重试")
            } catch (_: SQLiteException) {
                if (isCurrentAccount(account)) showError("附件未存入发件箱，请重试")
            } finally {
                cleanupOnce()
                finish(saved)
            }
        }
    }

    private suspend fun failed(
        error: Exception,
        expected: Session? = accounts.session,
    ) {
        val invalidSession = error is DeviceCredentialLost || error is ApiException && error.status == 401
        val message =
            when (error) {
                is ApiException -> error.message
                is SessionChanged -> error.message
                is DeviceCredentialLost -> error.message
                is ConnectionConfiguration -> error.message
                is MomentConfirmationFailed -> error.message
                is LocalPersistenceException -> error.message
                is UploadSourceUnavailable -> error.message
                is IllegalArgumentException -> error.message
                is SQLiteException -> STORAGE_WRITE_ERROR
                is IOException -> "连接失败，请检查服务器地址和网络"
                else -> throw error
            }
        if (invalidSession) {
            fun recordForgetFailure() {
                if (accounts.session === expected) {
                    val notice =
                        if (message.isNullOrBlank()) "本机登录状态未能清除"
                        else "$message，本机登录状态未能清除"
                    mutable.update { it.withError(notice) }
                }
            }
            val forgotten =
                try {
                    withContext(Dispatchers.IO) {
                        accounts.forgetSession(expected)
                    }
                } catch (_: SQLiteException) {
                    recordForgetFailure()
                    return
                } catch (_: LocalPersistenceException) {
                    recordForgetFailure()
                    return
                }
            if (!forgotten) return
        }
        if (startupSettled) {
            refreshOrRecover(
                allowStorageError = false,
                expected = if (invalidSession) null else expected,
            )
        }
        if (invalidSession) connection.forget()
        if (if (invalidSession) accounts.session == null else accounts.session === expected) {
            mutable.update { it.withError(message) }
        }
    }

    private fun action(
        block: suspend () -> Unit,
        completed: (() -> Unit)? = null,
        connectionChange: Boolean = false,
        settled: () -> Unit = {},
        expected: Session? = accounts.session,
    ) {
        acceptAction(
            block = block,
            completed = completed,
            connectionChange = connectionChange,
            settled = settled,
            expected = expected,
        )
    }

    private fun acceptAction(
        block: suspend () -> Unit,
        completed: (() -> Unit)? = null,
        connectionChange: Boolean = false,
        settled: () -> Unit = {},
        expected: Session? = accounts.session,
    ): Boolean {
        if (mutable.value.busy || (!connectionChange && accounts.session !== expected)) {
            settled()
            return false
        }
        mutable.update { it.copy(busy = true, errorNotice = null) }
        viewModelScope.launch {
            if (connectionChange) {
                startupRestore?.cancel()
                connection.suspendConnection()
                outbox.awaitIdle()
            }
            try {
                val committed =
                    try {
                        withContext(Dispatchers.IO) { block() }
                        true
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (connectionChange || accounts.session === expected) {
                            val authRejected = !connectionChange &&
                                (error is DeviceCredentialLost || (error is ApiException && error.status == 401))
                            if (authRejected) {
                                if (expected != null && accounts.session === expected) {
                                    mutable.update { current ->
                                        if (accounts.session === expected) {
                                            current.withErrorIfEmpty("操作未完成，连接恢复后会重新验证")
                                        } else {
                                            current
                                        }
                                    }
                                }
                            } else {
                                failed(error, expected)
                            }
                        }
                        false
                    }
                if (committed) {
                    if (connectionChange) {
                        startupSettled = true
                        cancelRefreshRecovery()
                    }
                    val targetSession = if (connectionChange) accounts.session else expected
                    refreshOrRecover(
                        allowStorageError = accounts.session === targetSession,
                        expected = targetSession,
                    )
                    if (accounts.session === targetSession) completed?.invoke()
                }
            } finally {
                mutable.update { it.copy(busy = false) }
                settled()
                if (connectionChange) {
                    if (!startupSettled && !mutable.value.initialized) {
                        startStartupRestore()
                    }
                    connection.restart()
                }
            }
        }
        return true
    }

    fun selectServer(address: String, saved: () -> Unit) =
        action(block = { accounts.selectServer(address) }, completed = saved, connectionChange = true)

    fun login(username: String, password: String) =
        action(
            block = { accounts.login(username = username, password = password) },
            connectionChange = true,
        )

    fun nickname(value: String, saved: () -> Unit) =
        action(block = { accounts.update(JSONObject().put("nickname", value.trim())) }, completed = saved)

    fun avatar(load: () -> String) =
        action(
            block = {
                val image =
                    try {
                        load()
                    } catch (error: SecurityException) {
                        throw IllegalArgumentException("无法读取头像，请重新选择", error)
                    } catch (error: IOException) {
                        throw IllegalArgumentException("无法读取头像，请重新选择", error)
                    }
                accounts.update(JSONObject().put("avatar", image))
            },
        )

    internal suspend fun findPerson(account: AccountScope, username: String): ContactLookup {
        val result = withContext(Dispatchers.IO) { chats.findPerson(username = username, session = account.session) }
        refreshOrRecover(allowStorageError = isCurrentAccount(account))
        return result
    }

    fun requestContact(peerId: String, requestId: String, account: AccountScope? = null, saved: () -> Unit) {
        val session = account?.session ?: accounts.session ?: return
        action(
            block = { chats.requestContact(peerId = peerId, requestId = requestId, session = session) },
            completed = saved,
            expected = session,
        )
    }

    fun acceptContact(requestId: String, account: AccountScope? = null, saved: () -> Unit = {}) {
        val session = account?.session ?: accounts.session ?: return
        action(
            block = { chats.acceptContact(requestId = requestId, session = session) },
            completed = saved,
            expected = session,
        )
    }

    fun changeContact(
        contact: HumanContact,
        change: ContactChange,
        remark: String = "",
        account: AccountScope? = null,
        saved: () -> Unit = {},
    ): Boolean {
        val session = if (account != null) {
            if (!isCurrentAccount(account)) return false
            account.session
        } else {
            accounts.session ?: return false
        }
        return acceptAction(
            block = {
                accounts.requireCurrent(session)
                chats.changeContact(contact, change, remark)
            },
            completed = saved,
            expected = session,
        )
    }

    fun logout() {
        var revoke: (() -> Unit)? = null
        action(
            block = { revoke = accounts.logout() },
            completed = {
                revoke?.let { request -> viewModelScope.launch(Dispatchers.IO) {
                    try {
                        request()
                    } catch (_: IOException) {
                        // 本机会话已经结束，服务端登录时会替换同一设备的旧会话。
                    }
                } }
            },
            connectionChange = true,
        )
    }

    fun saveCharacter(
        config: JSONObject,
        remark: String,
        roleId: String?,
        presetId: String?,
        requestId: String,
        isPreset: Boolean,
        saved: (String) -> Unit,
    ) {
        var result = JSONObject()
        action(
            block = {
                val path =
                    if (isPreset) "/v1/presets" + (presetId?.let { "/$it" } ?: "")
                    else "/v1/roles" + (roleId?.let { "/$it" } ?: "")
                val body = if (isPreset) JSONObject(config.toString())
                    else JSONObject().put("config", config).apply { if (roleId == null) put("remark", remark) }
                if (roleId == null && presetId == null) body.put("id", requestId)
                result = if (isPreset) {
                    chats.presetCommand(path, if (presetId == null) "POST" else "PUT", body)
                } else {
                    chats.roleCommand(path, if (roleId == null) "POST" else "PATCH", body)
                }
            },
            completed = { saved(result.getString("id")) },
        )
    }

    fun roleRemark(roleId: String, before: String, value: String, saved: () -> Unit) =
        action(block = {
            chats.roleCommand("/v1/roles/$roleId/remark", "PATCH", JSONObject().put("before", before).put("remark", value))
        }, completed = saved)

    fun contact(roleId: String, active: Boolean) =
        action(
            block = {
                chats.roleCommand(
                    "/v1/roles/$roleId/contact",
                    "PUT",
                    JSONObject().put("state", if (active) "active" else "inactive"),
                )
            }
        )

    internal fun syncConfirmationPage(entryKey: String?) {
        if (activeConfirmationEntry == entryKey) return
        activeConfirmationEntry = entryKey
        mutable.update { current ->
            val kept = current.pendingConfirmations.filterKeys { it == entryKey }
            if (kept.size == current.pendingConfirmations.size) current
            else current.copy(pendingConfirmations = kept)
        }
    }

    internal fun isConfirmationProjectionValid(
        chat: ChatData,
        profile: Profile?,
        pending: PendingConfirmation,
    ): Boolean = when (pending.action) {
        DestructiveAction.DissolveGroup ->
            chat.groups.firstOrNull { it.id == pending.targetId }?.let { it.state != "dissolved" } == true
        DestructiveAction.DissolveSharedGroup -> {
            val group = chat.sharedGroups.firstOrNull { it.id == pending.targetId }
            val me = group?.members?.firstOrNull { it.id == profile?.id }
            group != null &&
                group.active &&
                me != null &&
                group.ownedBy(me.id) &&
                group.membershipId == pending.groupMembershipId &&
                me.membershipId == pending.memberMembershipId
        }
        DestructiveAction.RevokeRole ->
            chat.friends.firstOrNull { it.id == pending.targetId }?.let { it.state != "revoked" } == true
    }

    private fun prepareConfirmation(
        account: AccountScope,
        entryKey: String,
        actionKind: DestructiveAction,
        targetId: String,
        groupMembershipId: String? = null,
        memberMembershipId: String? = null,
        request: suspend () -> JSONObject,
    ) {
        if (!isCurrentAccount(account)) return
        val current = mutable.value
        if (current.busy || current.accountScope !== account || activeConfirmationEntry != entryKey) return
        val preparing = PendingConfirmation(
            intentId = UUID.randomUUID().toString(),
            sessionId = account.session.id,
            entryKey = entryKey,
            action = actionKind,
            targetId = targetId,
            groupMembershipId = groupMembershipId,
            memberMembershipId = memberMembershipId,
        )
        if (!isConfirmationProjectionValid(current.chat, current.profile, preparing)) return
        mutable.update { state ->
            if (state.accountScope !== account || activeConfirmationEntry != entryKey) state
            else state.copy(pendingConfirmations = state.pendingConfirmations + (entryKey to preparing))
        }
        var confirmed: PendingConfirmation? = null
        action(
            block = {
                val response = request()
                val now = SystemClock.elapsedRealtime()
                val waitMs = ceil(response.getDouble("wait_seconds") * 1000.0).toLong()
                    .coerceIn(0L, Long.MAX_VALUE - now)
                confirmed = preparing.copy(token = response.getString("confirmation_id"), readyAtElapsedMs = now + waitMs)
            },
            completed = {
                val ready = checkNotNull(confirmed)
                mutable.update { state ->
                    if (
                        !isCurrentAccount(account) ||
                        state.accountScope !== account ||
                        state.pendingConfirmations[entryKey] != preparing
                    ) {
                        state
                    } else if (
                        activeConfirmationEntry != entryKey ||
                        !isConfirmationProjectionValid(state.chat, state.profile, preparing)
                    ) {
                        state.copy(pendingConfirmations = state.pendingConfirmations - entryKey)
                    } else {
                        state.copy(
                            pendingConfirmations = state.pendingConfirmations + (entryKey to ready),
                        )
                    }
                }
            },
            settled = {
                mutable.update { state ->
                    if (state.pendingConfirmations[entryKey] == preparing) {
                        state.copy(pendingConfirmations = state.pendingConfirmations - entryKey)
                    } else {
                        state
                    }
                }
            },
            expected = account.session,
        )
    }

    internal fun dismissPendingConfirmation(
        account: AccountScope,
        entryKey: String,
        intentId: String,
        token: String,
    ) {
        if (!isCurrentAccount(account)) return
        mutable.update { current ->
            if (current.accountScope !== account) return@update current
            val existing = current.pendingConfirmations[entryKey] ?: return@update current
            if (existing.intentId != intentId || existing.token != token) current
            else current.copy(pendingConfirmations = current.pendingConfirmations - entryKey)
        }
    }

    internal fun confirmPendingAction(
        account: AccountScope,
        entryKey: String,
        intentId: String,
        token: String,
    ) {
        if (!isCurrentAccount(account)) return
        val current = mutable.value
        if (current.busy || current.accountScope !== account || activeConfirmationEntry != entryKey) return
        val pending = current.pendingConfirmations[entryKey] ?: return
        val readyAt = pending.readyAtElapsedMs ?: return
        if (
            pending.sessionId != account.session.id ||
            pending.intentId != intentId ||
            pending.token != token ||
            SystemClock.elapsedRealtime() < readyAt ||
            !isConfirmationProjectionValid(current.chat, current.profile, pending)
        ) return
        if (!mutable.compareAndSet(current, current.copy(pendingConfirmations = current.pendingConfirmations - entryKey))) {
            return
        }
        val expected = account.session
        val body = JSONObject().put("confirmation_id", token)
        action(
            block = {
                when (pending.action) {
                    DestructiveAction.DissolveGroup -> accounts.writeConfirmed(
                        path = "/v1/groups/${pending.targetId}/dissolve", method = "POST",
                        kind = SyncKind.Group, body = body, expected = expected,
                    )
                    DestructiveAction.DissolveSharedGroup -> sharedGroups.dissolve(pending.targetId, token, expected)
                    DestructiveAction.RevokeRole -> accounts.writeConfirmed(
                        path = "/v1/roles/${pending.targetId}/revoke", method = "POST",
                        kind = SyncKind.Role, body = body, expected = expected,
                    )
                }
            },
            expected = expected,
        )
    }

    internal fun requestRevocation(account: AccountScope, entryKey: String, roleId: String) =
        prepareConfirmation(
            account = account,
            entryKey = entryKey,
            actionKind = DestructiveAction.RevokeRole,
            targetId = roleId,
        ) {
            accounts.command(session = account.session, path = "/v1/roles/$roleId/revocation-confirmation", method = "POST")
        }

    fun deletePreset(id: String, account: AccountScope? = null): Boolean {
        val session = if (account != null) {
            if (!isCurrentAccount(account)) return false
            account.session
        } else {
            accounts.session ?: return false
        }
        return acceptAction(
            block = {
                accounts.requireCurrent(session)
                chats.deletePreset(id)
            },
            expected = session,
        )
    }

    fun defaults(prepare: String, reply: String, saved: () -> Unit) =
        action(
            block = {
                chats.saveDefaults(JSONObject().put("prepare_model", prepare).put("reply_model", reply))
            },
            completed = saved,
        )

    fun activityLimits(value: JSONObject, saved: () -> Unit) =
        action(
            block = { chats.saveActivityLimits(value) },
            completed = saved,
        )

    internal fun draftSelection(conversationId: String, text: String): TextRange =
        draftSelections[mutable.value.identityKey to conversationId]
            ?.takeIf { it.first == text }?.second ?: TextRange(text.length)

    internal fun acceptsDraftEdits(account: AccountScope, conversationId: String, revision: Long): Boolean {
        val recovery = mutable.value.draftRecovery(conversationId)
        return isCurrentAccount(account) && !recovery.pending && recovery.revision == revision
    }

    internal fun persistDraft(
        account: AccountScope,
        conversationId: String,
        revision: Long,
        value: ChatDraft,
        selection: TextRange,
    ): Boolean {
        if (!acceptsDraftEdits(account, conversationId, revision)) return false
        val session = account.session
        val key = identity(session) to conversationId
        if (value.text.isEmpty()) draftSelections.remove(key)
        else draftSelections[key] = value.text to selection
        if (chatDraft(conversationId).copy(updatedAt = 0) != value.copy(updatedAt = 0)) {
            draft(session, conversationId, value)
        } else {
            pendingDrafts[key]?.let { pending ->
                if (
                    pending.copy(updatedAt = 0) == value.copy(updatedAt = 0) &&
                    !draftSubmissions.isReserved(session, conversationId, pending) &&
                    !draftSubmissions.isRetainedDraft(session, conversationId, pending)
                ) {
                    queueDraftWrite(session, conversationId, pending)
                }
            }
        }
        return true
    }

    fun chatDraft(conversationId: String): ChatDraft = mutable.value.chat.drafts[conversationId] ?: ChatDraft()

    private fun draft(session: Session, conversationId: String, value: ChatDraft) {
        val identity = identity(session)
        val key = identity to conversationId
        val updated = value.touched(after = maxOf(
            chatDraft(conversationId).updatedAt,
            draftSubmissions.latestRevision(session, conversationId),
        ))
        pendingDrafts[key] = updated
        mutable.update { current ->
            if (current.identityKey == identity) {
                current.copy(chat = current.chat.copy(drafts = current.chat.drafts.withDraft(conversationId, updated)))
            } else current
        }
        queueDraftWrite(session, conversationId, updated)
    }

    private fun sameDraftRevision(left: ChatDraft, right: ChatDraft): Boolean =
        left === right || (left.updatedAt == right.updatedAt && left == right)

    private fun clearSubmittedPendingDraft(session: Session, conversationId: String, originalDraft: ChatDraft?) {
        val submitted = originalDraft ?: return
        val key = identity(session) to conversationId
        val pending = pendingDrafts[key] ?: return
        if (sameDraftRevision(pending, submitted)) pendingDrafts.remove(key)
    }

    private fun queueDraftWrite(session: Session, conversationId: String, updated: ChatDraft) {
        val key = identity(session) to conversationId
        localWrites.trySend {
            if (pendingDrafts[key] !== updated) return@trySend
            projection.withLock {
                withContext(Dispatchers.IO) { accounts.local.saveDraft(session, conversationId, updated) }
                if (pendingDrafts[key] === updated) pendingDrafts.remove(key)
            }
        }
    }

    private fun hasWritableConversationAccess(
        session: Session,
        conversationId: String,
        membershipId: String?,
    ): Boolean {
        val access = chats.cached(session).historyAccess[conversationId]
        return access != null && access.canSend && access.generation == membershipId
    }

    /** 在 IO 线程持账号锁并在单条 SQLite 事务内复核会话实例与最新可发送权限后再落库。 */
    private fun tryCommitConversationWrite(
        session: Session,
        conversationId: String,
        membershipId: String?,
        write: () -> Boolean,
    ): Boolean = try {
        accounts.commit(session) {
            accounts.local.readProjection {
                if (!hasWritableConversationAccess(session, conversationId, membershipId)) {
                    return@readProjection false
                }
                write()
            }
        }
    } catch (_: SessionChanged) {
        false
    }

    internal fun send(
        account: AccountScope,
        conversationId: String,
        text: String,
        links: MessageLinks = MessageLinks(),
        membershipId: String? = null,
        originalDraft: ChatDraft? = null,
        enqueued: (Boolean) -> Unit = {},
    ): Boolean {
        if (!canSendInConversation(account, conversationId, membershipId)) return false
        val session = account.session
        val reservation = if (originalDraft != null) {
            if (chatDraft(conversationId) != originalDraft) return false
            val reserved = draftSubmissions.reserve(session, conversationId, originalDraft) ?: return false
            mutable.update { current ->
                if (current.accountScope?.session === session) {
                    current.copy(chat = current.chat.copy(drafts = current.chat.drafts - conversationId))
                } else {
                    current
                }
            }
            reserved
        } else {
            null
        }
        val message = draftSubmissions.message(
            session = session,
            conversation = conversationId,
            id = UUID.randomUUID().toString(),
            text = text,
            links = links,
            membership = membershipId,
            original = originalDraft,
        )
        val committed = CompletableDeferred<Unit>()
        var handedOff = false
        var cancelledBeforeRun = false
        val settled = AtomicBoolean(false)
        fun onSubmissionEnd() {
            if (!settled.compareAndSet(false, true)) return
            if (!handedOff) {
                draftSubmissions.release(reservation)
                if (reservation != null && accounts.session === session) {
                    viewModelScope.launch {
                        if (accounts.session === session) {
                            refreshOrRecover(allowStorageError = false, expected = session)
                        }
                    }
                }
            } else if (!committed.isCompleted) {
                cancelledBeforeRun = true
            }
        }
        submitMessage(
            session = session,
            conversationId = conversationId,
            onComplete = ::onSubmissionEnd,
        ) {
            currentCoroutineContext().ensureActive()
            val writeTask: suspend () -> Unit = {
                try {
                    val outcome = projection.withLock {
                        if (cancelledBeforeRun) {
                            draftSubmissions.release(reservation)
                            return@withLock null
                        }
                        val result = try {
                            draftSubmissions.enqueue(
                                session = session,
                                message = message,
                                reservation = reservation,
                            ) { row ->
                                tryCommitConversationWrite(
                                    session = session,
                                    conversationId = conversationId,
                                    membershipId = membershipId,
                                ) {
                                    accounts.local.enqueue(session, row)
                                    true
                                }
                            }
                        } catch (_: SQLiteException) {
                            DraftEnqueueOutcome.RetainedFailed
                        }
                        if (result.isDurable) {
                            clearSubmittedPendingDraft(session, conversationId, originalDraft)
                        } else if (result == DraftEnqueueOutcome.RetainedFailed && originalDraft != null) {
                            val key = identity(session) to conversationId
                            val pendingBefore = pendingDrafts[key]
                            if (pendingBefore != null && sameDraftRevision(pendingBefore, originalDraft)) {
                                val observed = try {
                                    withContext(Dispatchers.IO) {
                                        accounts.local.draftVersion(session, conversationId)
                                    }
                                } catch (_: SQLiteException) {
                                    null
                                }
                                if (
                                    observed != null &&
                                    observed < originalDraft.updatedAt &&
                                    accounts.session === session &&
                                    pendingDrafts[key] === pendingBefore
                                ) {
                                    draftSubmissions.recordDiskBaseline(session, message.id, originalDraft, observed)
                                }
                            }
                        }
                        result
                    }
                    if (outcome == null) {
                        if (reservation != null && accounts.session === session) {
                            refreshOrRecover(allowStorageError = false, expected = session)
                        }
                    } else {
                        val saved = outcome.isPending
                        if (saved) outbox.requestDelivery()
                        if (accounts.session === session &&
                            (saved || originalDraft != null || outcome == DraftEnqueueOutcome.Expired)
                        ) {
                            refreshOrRecover(
                                allowStorageError = saved && accounts.session === session,
                                expected = session,
                            )
                        }
                        if (accounts.session === session) {
                            if (!saved && outcome != DraftEnqueueOutcome.Expired) {
                                showError("发送失败，请重试")
                            }
                            enqueued(saved)
                        }
                    }
                } finally {
                    committed.complete(Unit)
                }
            }
            check(localWrites.trySend(writeTask).isSuccess)
            handedOff = true
            committed.await()
        }
        return true
    }

    internal fun retryMessage(
        account: AccountScope,
        conversationId: String,
        id: String,
        membershipId: String? = null,
    ) {
        if (!canSendInConversation(account, conversationId, membershipId)) return
        val session = account.session
        localWrites.trySend {
            val outcome = projection.withLock {
                if (accounts.session !== session) return@trySend
                val retained = draftSubmissions.retained(session, id)
                if (retained != null) {
                    if (retained.conversationId != conversationId) return@trySend
                    val result = draftSubmissions.enqueue(
                        session = session,
                        message = retained.copy(status = "pending", membershipId = membershipId),
                    ) { row ->
                        tryCommitConversationWrite(
                            session = session,
                            conversationId = conversationId,
                            membershipId = membershipId,
                        ) {
                            accounts.local.enqueue(session, row)
                            true
                        }
                    }
                    if (result.isDurable) {
                        clearSubmittedPendingDraft(session, retained.conversationId, retained.originalDraft)
                    }
                    result
                } else {
                    val updated = try {
                        withContext(Dispatchers.IO) {
                            tryCommitConversationWrite(
                                session = session,
                                conversationId = conversationId,
                                membershipId = membershipId,
                            ) {
                                accounts.local.retryOutbox(
                                    session = session,
                                    conversationId = conversationId,
                                    id = id,
                                    membershipId = membershipId,
                                )
                            }
                        }
                    } catch (_: SQLiteException) {
                        if (accounts.session === session) showError(STORAGE_WRITE_ERROR)
                        return@trySend
                    }
                    if (updated) DraftEnqueueOutcome.Pending else DraftEnqueueOutcome.Expired
                }
            }
            if (outcome.isPending) outbox.requestDelivery()
            if (accounts.session === session) {
                refreshOrRecover(
                    allowStorageError = outcome.isPending && accounts.session === session,
                    expected = session,
                )
                if (!outcome.isPending && outcome != DraftEnqueueOutcome.Expired) {
                    showError("发送失败，请重试")
                }
            }
        }
    }

    /** 确认时保存编辑器的最新输入，使恢复和离页保存共用本地写入顺序。 */
    internal fun restoreMessageDraft(
        account: AccountScope,
        revision: Long,
        message: ChatMessage,
        value: ChatDraft,
        selection: TextRange,
        membershipId: String? = null,
    ) {
        val conversationId = message.conversationId
        if (!canSendInConversation(account, conversationId, membershipId)) return
        if (!persistDraft(account, conversationId, revision, value, selection)) return
        val session = account.session
        val expected = chatDraft(conversationId)
        val key = identity(session) to conversationId
        val requestPending = pendingDrafts[key]
        val requestReservedPending = requestPending?.takeIf {
            !it.isEmpty && draftSubmissions.isReserved(session, conversationId, it)
        }
        val floorAtRequest = maxOf(
            expected.updatedAt,
            draftSubmissions.latestRevision(session, conversationId),
            requestPending?.updatedAt ?: 0L,
        )
        mutable.update { current ->
            current.copy(
                draftRecoveries = current.draftRecoveries + (conversationId to DraftRecovery(revision, pending = true)),
            )
        }
        localWrites.trySend {
            var restored: ChatDraft? = null
            var scopeInvalidated = false
            try {
                projection.withLock {
                    if (!isCurrentAccount(account)) return@trySend
                    if (!canSendInConversation(account, conversationId, membershipId)) {
                        scopeInvalidated = true
                        return@withLock
                    }
                    if (chatDraft(conversationId) != expected) return@withLock
                    val startPending = pendingDrafts[key]
                    val startReservedPending = startPending?.takeIf {
                        !it.isEmpty && draftSubmissions.isReserved(session, conversationId, it)
                    }
                    val revisionFloor = maxOf(
                        floorAtRequest,
                        expected.updatedAt,
                        draftSubmissions.latestRevision(session, conversationId),
                        startPending?.updatedAt ?: 0L,
                    )
                    val retainedOriginal = draftSubmissions.retained(session, message.id)?.originalDraft
                    restored = draftSubmissions.restore(
                        session = session,
                        message = message,
                        current = expected,
                        revisionFloor = revisionFloor,
                        pendingDraft = startPending,
                        commit = { run ->
                            try {
                                accounts.commit(session) {
                                    accounts.local.readProjection { run() }
                                }
                            } catch (_: SessionChanged) {
                                scopeInvalidated = true
                                null
                            }
                        },
                        canStart = {
                            val allowed = canSendInConversation(account, conversationId, membershipId) &&
                                hasWritableConversationAccess(session, conversationId, membershipId)
                            if (!allowed) scopeInvalidated = true
                            allowed
                        },
                    )
                    if (restored != null) {
                        pendingDrafts[key]?.let { current ->
                            val clearBaseline = current == expected
                            val clearObservedReserved =
                                (requestReservedPending != null && sameDraftRevision(current, requestReservedPending)) ||
                                    (startReservedPending != null && sameDraftRevision(current, startReservedPending))
                            val clearRetainedOwnPending =
                                retainedOriginal != null && sameDraftRevision(current, retainedOriginal)
                            if (clearBaseline || clearObservedReserved || clearRetainedOwnPending) {
                                pendingDrafts.remove(key)
                            }
                        }
                        if (isCurrentAccount(account)) draftSelections.remove(key)
                    }
                }
                if (!isCurrentAccount(account)) return@trySend
                if (!scopeInvalidated) {
                    refreshOrRecover(allowStorageError = restored != null && isCurrentAccount(account))
                    if (restored == null && isCurrentAccount(account)) {
                        showError("草稿或待发消息已更新，请重新选择恢复")
                    }
                }
            } finally {
                if (isCurrentAccount(account)) {
                    val visible = restored ?: chatDraft(conversationId)
                    // 版本冲突也可能留下另一份已提交草稿，此时重新绑定编辑器。
                    val next = if (restored != null || visible != expected) revision + 1 else revision
                    mutable.update { current ->
                        if (current.accountScope !== account) return@update current
                        current.copy(
                            chat = if (restored != null) {
                                current.chat.copy(drafts = current.chat.drafts.withDraft(conversationId, visible))
                            } else {
                                current.chat
                            },
                            draftRecoveries = current.draftRecoveries +
                                (conversationId to DraftRecovery(revision = next, restored = restored != null)),
                        )
                    }
                }
            }
        }
    }

    internal fun markRead(scope: HistoryReadScope, conversationId: String, message: ChatMessage) =
        readReceipts.submit(scope, conversationId, message)

    fun retryReply(conversationId: String, roleId: String, failureId: String) = action(block = {
        val session = accounts.current()
        val query = "role_id=" + android.net.Uri.encode(roleId) + "&failure_id=" + android.net.Uri.encode(failureId)
        try {
            accounts.command(session, "/v1/conversations/$conversationId/retry?$query", "POST")
        } catch (error: ApiException) {
            if (error.code == "reply_failure_changed") accounts.pullAfterWrite(session)
            throw error
        }
        accounts.pullAfterWrite(session)
    })

    internal fun completedMomentDraftExits(account: AccountScope): Set<String> =
        if (isCurrentAccount(account)) {
            mutable.value.momentDraftExits.filterValues { it == MomentDraftExit.Closed }.keys
        } else emptySet()

    /** 提交退出决定，草稿落盘后由当前导航移除发起操作的页面。 */
    internal fun saveMomentDraft(account: AccountScope, entryKey: String, draft: MomentDraft?) {
        if (!isCurrentAccount(account)) return
        when (mutable.value.momentDraftExits[entryKey]) {
            MomentDraftExit.Saving, MomentDraftExit.Closed -> return
            MomentDraftExit.Failed, null -> Unit
        }
        val session = account.session
        fun record(status: MomentDraftExit) {
            mutable.update { current ->
                if (current.accountScope === account && accounts.session === session) {
                    current.copy(momentDraftExits = current.momentDraftExits + (entryKey to status))
                } else current
            }
        }
        record(MomentDraftExit.Saving)
        localWrites.trySend {
            val saved = try {
                withContext(Dispatchers.IO) {
                    if (accounts.session === session) moments.saveDraft(session, draft) else null
                }
            } catch (error: IOException) {
                if (isCurrentAccount(account)) {
                    record(MomentDraftExit.Failed)
                    showError(error.message ?: "草稿保存失败")
                }
                return@trySend
            }
            if (saved == null || !isCurrentAccount(account)) return@trySend
            try {
                refreshOrRecover(allowStorageError = saved.omittedPhotos == 0 && isCurrentAccount(account))
            } finally {
                record(MomentDraftExit.Closed)
            }
            if (saved.omittedPhotos > 0 && isCurrentAccount(account)) {
                showError(
                    if (saved.kept) "${saved.omittedPhotos} 张图片无法读取，已保留其余草稿"
                    else "${saved.omittedPhotos} 张图片无法读取，未保留草稿"
                )
            }
        }
    }

    internal fun currentMomentAttempt(account: AccountScope, id: String): AttemptedMomentPublish? =
        if (isCurrentAccount(account)) mutable.value.attemptedMoments[id]?.takeIf {
            it.sessionId == account.session.id
        } else null

    internal fun publishMoment(
        account: AccountScope,
        id: String,
        sourceDraftId: String?,
        text: String,
        audience: Set<String>?,
        images: List<Pair<String, () -> MediaInput>>,
        saved: () -> Unit,
        photoLocations: List<String> = emptyList(),
    ) {
        if (!isCurrentAccount(account) || mutable.value.busy) return
        val session = account.session
        val earlierAttempt = currentMomentAttempt(account, id)
        val frozenAttempt = AttemptedMomentPublish(
            sessionId = session.id,
            postId = id,
            publicAudience = audience == null,
            audience = audience?.sorted().orEmpty(),
            text = text,
            photoIds = images.map { it.first },
            imageIds = earlierAttempt?.imageIds.orEmpty(),
            sourceDraftId = if (earlierAttempt != null) earlierAttempt.sourceDraftId else sourceDraftId,
        )
        if (earlierAttempt != null && earlierAttempt != frozenAttempt) return
        action(
            block = {
                moments.publish(
                    session = session,
                    id = id,
                    text = text,
                    audience = audience,
                    images = images,
                    sourceDraftId = sourceDraftId,
                    wasDispatched = earlierAttempt != null,
                    onPostDispatched = { dispatched ->
                        if (isCurrentAccount(account)) {
                            val recorded = AttemptedMomentPublish(
                                sessionId = session.id,
                                postId = dispatched.postId,
                                publicAudience = dispatched.audience == null,
                                audience = dispatched.audience.orEmpty(),
                                text = dispatched.text,
                                photoIds = dispatched.photoIds,
                                imageIds = dispatched.imageIds,
                                sourceDraftId = dispatched.sourceDraftId,
                            )
                            mutable.update { current ->
                                if (current.accountScope !== account) current
                                else current.copy(attemptedMoments = current.attemptedMoments + (id to recorded))
                            }
                        }
                    },
                    onPostRejected = {
                        if (isCurrentAccount(account)) {
                            mutable.update { current ->
                                val recorded = current.attemptedMoments[id]
                                val matches = recorded != null &&
                                    recorded.sessionId == session.id &&
                                    recorded.publicAudience == frozenAttempt.publicAudience &&
                                    recorded.audience == frozenAttempt.audience &&
                                    recorded.text == frozenAttempt.text &&
                                    recorded.photoIds == frozenAttempt.photoIds
                                if (current.accountScope !== account || !matches) current
                                else current.copy(attemptedMoments = current.attemptedMoments - id)
                            }
                        }
                    },
                    photoLocations = photoLocations,
                )
            },
            completed = {
                if (isCurrentAccount(account)) {
                    mutable.update { current ->
                        if (current.accountScope !== account) current
                        else current.copy(
                            attemptedMoments = current.attemptedMoments - id,
                            settledMomentIds = current.settledMomentIds + id,
                        )
                    }
                }
                saved()
            },
            expected = session,
        )
    }

    internal fun settlePublishedMoment(account: AccountScope, postId: String, sourceDraftId: String?) {
        if (!isCurrentAccount(account)) return
        if (!mutable.value.canSettleMoment(account, postId, sourceDraftId)) return
        viewModelScope.launch {
            try {
                val settled = withContext(Dispatchers.IO) {
                    moments.settlePublished(
                        session = account.session,
                        id = postId,
                        sourceDraftId = sourceDraftId,
                    )
                }
                if (settled && isCurrentAccount(account)) {
                    mutable.update { current ->
                        if (current.accountScope !== account) current
                        else current.copy(
                            attemptedMoments = current.attemptedMoments - postId,
                            settledMomentIds = current.settledMomentIds + postId,
                        )
                    }
                    refreshOrRecover(allowStorageError = isCurrentAccount(account))
                }
            } catch (_: SessionChanged) {
                Unit
            } catch (_: ProjectionChanged) {
                Unit
            } catch (error: MomentConfirmationFailed) {
                if (isCurrentAccount(account)) showError(error.message ?: "动态确认保存失败，请重试")
            }
        }
    }

    internal fun momentLike(account: AccountScope, id: String, liked: Boolean) =
        action(
            block = { moments.like(session = account.session, postId = id, liked = liked) },
            expected = account.session,
        )

    internal fun momentComment(
        account: AccountScope,
        postId: String,
        id: String,
        text: String,
        replyTo: String?,
        mentions: Set<String>,
    ) = action(
        block = {
            moments.comment(
                session = account.session,
                postId = postId,
                id = id,
                text = text,
                replyTo = replyTo,
                mentions = mentions,
            )
        },
        completed = {
            if (isCurrentAccount(account)) {
                val confirmation = ConfirmedMomentComment(
                    postId = postId,
                    replyTo = replyTo,
                    commentId = id,
                )
                mutable.update { current ->
                    if (current.accountScope !== account) current
                    else current.copy(
                        confirmedMomentComments =
                            current.confirmedMomentComments + (confirmation.targetKey to confirmation),
                    )
                }
            }
        },
        expected = account.session,
    )

    internal fun consumeConfirmedMomentComment(account: AccountScope, targetKey: String, commentId: String) {
        if (!isCurrentAccount(account)) return
        mutable.update { current ->
            if (current.accountScope !== account) return@update current
            val confirmed = current.confirmedMomentComments[targetKey] ?: return@update current
            if (confirmed.commentId != commentId) current
            else current.copy(confirmedMomentComments = current.confirmedMomentComments - targetKey)
        }
    }

    internal suspend fun momentMentionable(account: AccountScope, postId: String): Set<String> =
        withContext(Dispatchers.IO) { moments.mentionable(session = account.session, postId = postId) }

    fun createGroup(requestId: String, title: String, roles: Set<String>, saved: (String) -> Unit) {
        var groupId = ""
        action(
            block = {
                groupId =
                    chats
                        .groupCommand(
                            path = "/v1/groups",
                            method = "POST",
                            body = JSONObject()
                                .put("id", requestId)
                                .put("title", title)
                                .put("role_ids", JSONArray(roles.toList())),
                        )
                        .getString("id")
            },
            completed = { saved(groupId) },
        )
    }

    fun groupMembers(id: String, roles: Set<String>, saved: () -> Unit) =
        action(
            block = {
                chats.groupCommand(
                    "/v1/groups/$id/members",
                    "PUT",
                    JSONObject().put("role_ids", JSONArray(roles.toList())),
                )
            },
            completed = saved,
        )

    fun groupField(id: String, field: String, value: String, account: AccountScope? = null): Boolean {
        val session = if (account != null) {
            if (!isCurrentAccount(account)) return false
            account.session
        } else {
            accounts.session ?: return false
        }
        return acceptAction(
            block = {
                accounts.requireCurrent(session)
                chats.groupCommand("/v1/groups/$id", "PATCH", JSONObject().put(field, value))
            },
            expected = session,
        )
    }

    fun groupAutonomy(id: String, enabled: Boolean) =
        action(
            block = {
                chats.groupCommand("/v1/groups/$id", "PATCH", JSONObject().put("allow_autonomy", enabled))
            },
        )

    fun groupNickname(id: String, roleId: String, value: String, account: AccountScope? = null): Boolean {
        val session = if (account != null) {
            if (!isCurrentAccount(account)) return false
            account.session
        } else {
            accounts.session ?: return false
        }
        return acceptAction(
            block = {
                accounts.requireCurrent(session)
                chats.groupCommand(
                    "/v1/groups/$id/members/$roleId/nickname",
                    "PUT",
                    JSONObject().put("nickname", value),
                )
            },
            expected = session,
        )
    }

    fun groupActive(id: String, active: Boolean) =
        action(
            block = {
                chats.groupCommand(
                    "/v1/groups/$id/state",
                    "PUT",
                    JSONObject().put("state", if (active) "active" else "inactive"),
                )
            }
        )

    internal fun requestDissolution(account: AccountScope, entryKey: String, id: String) =
        prepareConfirmation(
            account = account,
            entryKey = entryKey,
            actionKind = DestructiveAction.DissolveGroup,
            targetId = id,
        ) {
            accounts.command(session = account.session, path = "/v1/groups/$id/dissolution-confirmation", method = "POST")
        }

    fun createSharedGroup(id: String, title: String, friends: Set<String>, roles: Set<String>, saved: () -> Unit) =
        action(block = { sharedGroups.create(id, title, friends, roles) }, completed = saved)

    internal fun inviteShared(account: AccountScope, group: SharedGroup, id: String, friends: Set<String>, saved: () -> Unit) {
        if (!isCurrentAccount(account)) return
        action(
            block = { sharedGroups.invite(group, id, friends, account.session) },
            completed = saved,
            expected = account.session,
        )
    }

    fun editShared(group: SharedGroup, field: String, value: Any, saved: () -> Unit = {}) =
        action(block = { sharedGroups.edit(group, field, value) }, completed = saved)

    fun addSharedRoles(group: SharedGroup, roles: Set<String>, saved: () -> Unit) =
        action(block = { sharedGroups.addRoles(group, roles) }, completed = saved)

    fun editSharedRole(group: SharedGroup, member: SharedGroupMember, field: String, value: Any) =
        action(block = { sharedGroups.editRole(group, member, field, value) })

    fun manageShared(
        group: SharedGroup,
        member: SharedGroupMember,
        operation: SharedMemberAction,
        account: AccountScope? = null,
    ): Boolean {
        val session = if (account != null) {
            if (!isCurrentAccount(account)) return false
            account.session
        } else {
            accounts.session ?: return false
        }
        return acceptAction(
            block = {
                accounts.requireCurrent(session)
                sharedGroups.manage(group, member, operation)
            },
            expected = session,
        )
    }

    internal fun requestSharedDissolution(
        account: AccountScope,
        entryKey: String,
        group: SharedGroup,
        member: SharedGroupMember,
    ) = prepareConfirmation(
        account = account,
        entryKey = entryKey,
        actionKind = DestructiveAction.DissolveSharedGroup,
        targetId = group.id,
        groupMembershipId = group.membershipId,
        memberMembershipId = member.membershipId,
    ) {
        sharedGroups.confirmation(group.id, account.session)
    }

    internal suspend fun cachedChatHead(scope: HistoryReadScope, id: String, anchor: String?): MessageWindow? =
        cachedHistory { history.cachedHead(scope, id, anchor) }

    internal suspend fun cachedChatNeighbor(scope: HistoryReadScope, id: String, edge: Long, newer: Boolean) =
        cachedHistory { history.cachedWindow(scope, id, edge, newer) }

    private suspend fun cachedHistory(load: () -> MessageWindow?): MessageWindow? =
        withContext(Dispatchers.IO) {
            try {
                load()
            } catch (_: HistoryChanged) {
                null
            } catch (_: SessionChanged) {
                null
            }
        }

    internal suspend fun cachedSearchMessages(
        scope: HistoryReadScope, id: String?, query: String, before: Long?,
    ) = withContext(Dispatchers.IO) { history.cachedSearch(scope, id, query, before) }

    internal suspend fun chatHistory(
        scope: HistoryReadScope, id: String, before: Long? = null, after: Long? = null, anchor: String? = null,
    ): MessageWindow = withContext(Dispatchers.IO) { history.history(scope, id, before, after, anchor) }

    internal suspend fun searchMessages(scope: HistoryReadScope, id: String?, query: String, before: Long?): MessageSearch =
        withContext(Dispatchers.IO) { history.search(scope, id, query, before) }

    internal suspend fun sharedAvatar(account: AccountScope, groupId: String, avatarId: String): String =
        withContext(Dispatchers.IO) { sharedGroups.avatar(session = account.session, groupId = groupId, avatarId = avatarId) }

    internal suspend fun memoryPage(
        scope: MemoryReadScope,
        query: String,
        keyword: Boolean,
        before: Long? = null,
        conversationId: String? = null,
        start: Instant? = null,
        end: Instant? = null,
    ): MemoryPageData =
        withContext(Dispatchers.IO) {
            memory.page(
                scope = scope,
                query = query,
                keyword = keyword,
                before = before,
                conversationId = conversationId,
                start = start,
                end = end,
            )
        }

    internal suspend fun memoryNearby(
        scope: MemoryReadScope,
        messageId: String,
        conversationId: String?,
    ): List<MemoryRecord> =
        withContext(Dispatchers.IO) {
            memory.nearby(scope = scope, messageId = messageId, conversationId = conversationId)
        }

    internal suspend fun memorySources(scope: MemoryReadScope): List<MemorySource> =
        withContext(Dispatchers.IO) { memory.sources(scope = scope) }

    internal suspend fun setMemoryAccess(scope: MemoryReadScope, sourceId: String, allowed: Boolean): Boolean {
        withContext(Dispatchers.IO) { memory.setAccess(scope = scope, sourceId = sourceId, allowed = allowed) }
        val session = scope.account.session
        return refreshOrRecover(
            allowStorageError = false,
            expected = session,
        )
    }

    private suspend fun sync(expected: Session, notifiedCursor: Long? = null): Boolean {
        val pulled =
            withContext(Dispatchers.IO) {
                accounts.requireCurrent(expected)
                if (notifiedCursor != null && notifiedCursor <= accounts.local.cursor(expected)) {
                    return@withContext false
                }
                accounts.pullEvents(expected)
                true
            }
        if (pulled) refresh()
        return pulled
    }

    private suspend fun refreshCatalog(expected: Session) {
        withContext(Dispatchers.IO) { accounts.refreshCatalog(expected) }
        refresh()
    }

    private suspend fun refreshDefaults(expected: Session) {
        withContext(Dispatchers.IO) { chats.syncDefaults(expected) }
        refresh()
    }

    private suspend fun refreshTimezone(expected: Session) {
        withContext(Dispatchers.IO) {
            val timezone = ZoneId.systemDefault().id
            if (timezone in ZoneId.getAvailableZoneIds() &&
                accounts.local.cache(expected).profile?.timezone != timezone
            ) {
                accounts.update(changes = JSONObject().put("timezone", timezone), expected = expected)
            }
        }
        refresh()
    }
}
