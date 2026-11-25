package local.aichat.app

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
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

/** 退出结果在本次登录内跟随编辑页标识，导航重建后也能应用。 */
enum class MomentDraftExit { Saving, Closed, Failed }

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

/** 页面消费账号状态、聊天投影和当前输入提示。 */
data class AppState(
    val initialized: Boolean = false,
    val signedIn: Boolean = false,
    val identityKey: String = "",
    val accountScope: AccountScope? = null,
    val profile: Profile? = null,
    val address: String = "",
    val busy: Boolean = false,
    val connection: ConnectionState = ConnectionState(),
    val error: String? = null,
    val chat: ChatData = ChatData(),
    val momentDraft: MomentDraft? = null,
    val savedMomentDraft: MomentDraft? = null,
    val momentDraftExits: Map<String, MomentDraftExit> = emptyMap(),
    val confirmedMomentId: String? = null,
    val attemptedMoments: Map<String, AttemptedMomentPublish> = emptyMap(),
    val settledMomentIds: Set<String> = emptySet(),
    val alerts: AlertSettings = AlertSettings(),
    val pendingAlerts: List<MessageAlert> = emptyList(),
    val followingConversation: String? = null,
) {
    val connected: Boolean get() = connection.httpReady

    /** 已尝试发帖与重新打开的同一份已同步草稿共用确认入口。 */
    internal fun canSettleMoment(account: AccountScope, postId: String, sourceDraftId: String?): Boolean =
        accountScope === account &&
            (attemptedMoments[postId]?.sessionId == account.session.id ||
                (sourceDraftId == postId && momentDraft?.id == postId)) &&
            chat.moments.any { it.id == postId && it.author.id == account.session.accountId }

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
    private val mutable = MutableStateFlow(AppState())
    val state = mutable.asStateFlow()
    private val connection = ConnectionCoordinator(
        scope = viewModelScope,
        currentSession = { accounts.session },
        networkHandle = { network.active?.networkHandle },
        networkChanges = network.changes().map { Unit },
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
                accounts.session.takeIf { state.httpReady && state.foreground }
            }.distinctUntilChanged { left, right -> left === right }) {
                withContext(Dispatchers.Main) { refresh() }
            }
        }
        viewModelScope.launch {
            accounts.identityChanges.collect { error ->
                connection.forget()
                refresh()
                mutable.update { it.copy(error = error.message) }
            }
        }
        viewModelScope.launch {
            refresh()
            for (write in localWrites) {
                try {
                    write()
                } catch (_: SQLiteException) {
                    showError("本机存储写入失败，请重试")
                }
            }
        }
    }

    private fun identity(session: Session?) =
        session?.let { "${it.serverId}:${it.accountId}" }.orEmpty()

    internal fun isCurrentAccount(account: AccountScope): Boolean =
        accounts.session === account.session && mutable.value.accountScope === account

    private fun Map<String, ChatDraft>.withDraft(conversationId: String, draft: ChatDraft) =
        if (draft.isEmpty) this - conversationId else this + (conversationId to draft)

    private suspend fun refresh() =
        projection.withLock {
            val session = accounts.session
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
            if (accounts.session !== session) return@withLock
            val identity = identity(session)
            val unsaved = pendingDrafts.entries.fold(data.first.drafts) { current, (key, draft) ->
                if (key.first == identity) current.withDraft(key.second, draft) else current
            }
            val drafts = session?.let { draftSubmissions.visible(it, unsaved) }.orEmpty()
            val queued = data.first.outbox + session?.let(draftSubmissions::recovered).orEmpty()
            val previous = mutable.value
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
                    attemptedMoments = nextAttempts,
                    settledMomentIds = nextSettled,
                    alerts = settings,
                    pendingAlerts = pending,
                    followingConversation = it.followingConversation.takeIf { sameAccount },
                )
            }
            if (!previous.initialized || previous.identityKey != identity ||
                previous.chat.conversations !== data.first.conversations ||
                previous.chat.historyAccess != data.first.historyAccess ||
                previous.chat.snapshotEpoch != data.first.snapshotEpoch
            ) {
                notifications.reconcile(identity, MessageAlertFeed(data.first, mutable.value.alerts)::accepts)
            }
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
        mutable.update { it.copy(error = null) }
    }

    fun showError(message: String) {
        mutable.update { it.copy(error = message) }
    }

    internal fun importSticker(account: AccountScope, source: () -> MediaInput) =
        action(block = {
            accounts.requireCurrent(account.session)
            media.upload(kind = "sticker", input = source(), uploader = account.session)
        })

    internal suspend fun stickerCatalog(account: AccountScope): List<MediaAsset> =
        withContext(Dispatchers.IO) { media.stickers(session = account.session) }

    internal suspend fun assetFile(account: AccountScope, asset: MediaAsset): File =
        withContext(Dispatchers.IO) { media.file(session = account.session, asset = asset) }

    private fun submitMessage(session: Session, conversationId: String, submit: suspend () -> Unit) {
        val key = identity(session) to conversationId
        val previous = submissions[key]
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            submit()
        }
        submissions[key] = job
        job.invokeOnCompletion {
            viewModelScope.launch {
                if (submissions[key] === job) submissions.remove(key)
            }
        }
        job.start()
    }

    fun queueMedia(
        conversationId: String,
        membershipId: String?,
        kind: String,
        source: () -> MediaInput,
        settled: (Boolean) -> Unit,
    ) {
        val session = accounts.session
        if (session == null) {
            settled(false)
            return
        }
        submitMessage(session, conversationId) {
            var saved = false
            try {
                withContext(Dispatchers.IO) {
                    outbox.enqueueMedia(session, conversationId, membershipId, kind, source)
                }
                saved = true
                refresh()
            } catch (error: IllegalArgumentException) {
                if (accounts.session === session) showError(error.message ?: "无法读取附件")
            } catch (_: IOException) {
                if (accounts.session === session) showError("附件未存入发件箱，请重试")
            } catch (_: SQLiteException) {
                if (accounts.session === session) showError("附件未存入发件箱，请重试")
            } finally {
                settled(saved)
            }
            if (saved) outbox.requestDelivery()
        }
    }

    private suspend fun failed(
        error: Exception,
        expected: Session? = accounts.session,
    ) {
        val invalidSession = error is DeviceCredentialLost || error is ApiException && error.status == 401
        if (invalidSession) {
            val forgotten =
                withContext(Dispatchers.IO) {
                    accounts.forgetSession(expected)
                }
            if (!forgotten) return
        }
        refresh()
        val message =
            when (error) {
                is ApiException -> error.message
                is SessionChanged -> error.message
                is DeviceCredentialLost -> error.message
                is ConnectionConfiguration -> error.message
                is MomentConfirmationFailed -> error.message
                is IllegalArgumentException -> error.message
                is IOException -> "连接失败，请检查服务器地址和网络"
                else -> throw error
            }
        if (invalidSession) connection.forget()
        mutable.update { it.copy(error = message) }
    }

    private fun action(
        block: suspend () -> Unit,
        completed: (() -> Unit)? = null,
        connectionChange: Boolean = false,
        settled: () -> Unit = {},
        expected: Session? = accounts.session,
    ) {
        if (mutable.value.busy || (!connectionChange && accounts.session !== expected)) {
            settled()
            return
        }
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            if (connectionChange) {
                connection.suspendConnection()
                outbox.awaitIdle()
            }
            try {
                withContext(Dispatchers.IO) { block() }
                refresh()
                if (connectionChange || accounts.session === expected) completed?.invoke()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (connectionChange || accounts.session === expected) {
                    if (connectionChange || error !is DeviceCredentialLost &&
                        (error !is ApiException || error.status != 401)
                    ) failed(error, expected)
                }
            } finally {
                mutable.update { it.copy(busy = false) }
                settled()
                if (connectionChange) connection.restart()
            }
        }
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
        action(block = { accounts.update(JSONObject().put("avatar", load())) })

    internal suspend fun findPerson(account: AccountScope, username: String): ContactLookup {
        val result = withContext(Dispatchers.IO) { chats.findPerson(username = username, session = account.session) }
        refresh()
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
        saved: () -> Unit = {},
    ) = action(block = { chats.changeContact(contact, change, remark) }, completed = saved)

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

    fun requestRevocation(roleId: String, show: (JSONObject) -> Unit) {
        var result = JSONObject()
        action(
            block = {
                result = accounts.command("/v1/roles/$roleId/revocation-confirmation", "POST")
            },
            completed = { show(result) },
        )
    }

    fun revoke(roleId: String, token: String) =
        action(
            block = {
                chats.roleCommand(
                    "/v1/roles/$roleId/revoke",
                    "POST",
                    JSONObject().put("confirmation_id", token),
                )
            }
        )

    fun deletePreset(id: String) = action(block = { chats.deletePreset(id) })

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

    internal fun persistDraft(identity: String, conversationId: String, value: ChatDraft, selection: TextRange) {
        val session = accounts.session ?: return
        if (identity(session) != identity) return
        val key = identity to conversationId
        if (value.text.isEmpty()) draftSelections.remove(key)
        else draftSelections[key] = value.text to selection
        if (chatDraft(conversationId).copy(updatedAt = 0) != value.copy(updatedAt = 0)) {
            draft(conversationId, value)
        } else {
            pendingDrafts[key]?.let { queueDraftWrite(session, conversationId, it) }
        }
    }

    fun chatDraft(conversationId: String): ChatDraft = mutable.value.chat.drafts[conversationId] ?: ChatDraft()

    private fun draft(conversationId: String, value: ChatDraft) {
        val session = accounts.session ?: return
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

    fun send(
        conversationId: String,
        text: String,
        links: MessageLinks = MessageLinks(),
        membershipId: String? = null,
        originalDraft: ChatDraft? = null,
        enqueued: (Boolean) -> Unit = {},
    ): Boolean {
        val session = accounts.session ?: return false
        if (originalDraft != null) {
            if (chatDraft(conversationId) != originalDraft) return false
            if (!draftSubmissions.reserve(session, conversationId, originalDraft)) return false
            mutable.update { it.copy(chat = it.chat.copy(drafts = it.chat.drafts - conversationId)) }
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
        submitMessage(session, conversationId) {
            val committed = CompletableDeferred<Unit>()
            localWrites.send {
                try {
                    val saved = try {
                        draftSubmissions.enqueue(session, message)
                    } catch (_: SQLiteException) {
                        false
                    }
                    if (saved) outbox.requestDelivery()
                    if (saved || originalDraft != null) refresh()
                    if (accounts.session === session) {
                        if (!saved) showError("发送失败，请重试")
                        enqueued(saved)
                    }
                } finally {
                    committed.complete(Unit)
                }
            }
            committed.await()
        }
        return true
    }

    fun retryMessage(id: String, membershipId: String? = null) {
        val session = accounts.session ?: return
        localWrites.trySend {
            val retained = draftSubmissions.retained(session, id)
            val queued = if (retained != null) {
                draftSubmissions.enqueue(session, retained.copy(status = "pending", membershipId = membershipId))
            } else {
                withContext(Dispatchers.IO) { accounts.local.retryOutbox(session, id, membershipId) }
                true
            }
            refresh()
            if (queued) outbox.requestDelivery()
            else if (accounts.session === session) showError("发送失败，请重试")
        }
    }

    fun restoreMessageDraft(message: ChatMessage, restored: (ChatDraft?) -> Unit) {
        val session = accounts.session
        if (session == null) {
            restored(null)
            return
        }
        val expected = chatDraft(message.conversationId)
        localWrites.trySend {
            if (chatDraft(message.conversationId) != expected) {
                showError("草稿已更改，请重新选择恢复")
                restored(null)
                return@trySend
            }
            var draft: ChatDraft? = null
            try {
                draft = draftSubmissions.restore(session, message, expected)
                refresh()
            } finally {
                restored(draft?.takeIf { accounts.session === session && chatDraft(message.conversationId) == it })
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
            val omitted = try {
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
            if (omitted == null || !isCurrentAccount(account)) return@trySend
            try {
                refresh()
            } finally {
                record(MomentDraftExit.Closed)
            }
            if (omitted > 0 && isCurrentAccount(account)) showError("$omitted 张图片无法读取，已保留其余草稿")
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
                    refresh()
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
        saved: () -> Unit,
    ) = action(
        block = {
            moments.comment(
                session = account.session, postId = postId, id = id, text = text, replyTo = replyTo, mentions = mentions,
            )
        },
        completed = saved,
        expected = account.session,
    )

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

    fun groupField(id: String, field: String, value: String) =
        action(block = { chats.groupCommand("/v1/groups/$id", "PATCH", JSONObject().put(field, value)) })

    fun groupAutonomy(id: String, enabled: Boolean) =
        action(
            block = {
                chats.groupCommand("/v1/groups/$id", "PATCH", JSONObject().put("allow_autonomy", enabled))
            },
        )

    fun groupNickname(id: String, roleId: String, value: String) =
        action(
            block = {
                chats.groupCommand(
                    "/v1/groups/$id/members/$roleId/nickname",
                    "PUT",
                    JSONObject().put("nickname", value),
                )
            }
        )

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

    fun requestDissolution(id: String, show: (JSONObject) -> Unit) {
        var result = JSONObject()
        action(
            block = {
                result = accounts.command("/v1/groups/$id/dissolution-confirmation", "POST")
            },
            completed = { show(result) },
        )
    }

    fun dissolveGroup(id: String, confirmation: String) =
        action(
            block = {
                chats.groupCommand(
                    "/v1/groups/$id/dissolve",
                    "POST",
                    JSONObject().put("confirmation_id", confirmation),
                )
            }
        )

    fun createSharedGroup(id: String, title: String, friends: Set<String>, roles: Set<String>, saved: () -> Unit) =
        action(block = { sharedGroups.create(id, title, friends, roles) }, completed = saved)

    fun inviteShared(group: SharedGroup, id: String, friends: Set<String>, saved: () -> Unit) =
        action(block = { sharedGroups.invite(group, id, friends) }, completed = saved)

    fun editShared(group: SharedGroup, field: String, value: Any, saved: () -> Unit = {}) =
        action(block = { sharedGroups.edit(group, field, value) }, completed = saved)

    fun addSharedRoles(group: SharedGroup, roles: Set<String>, saved: () -> Unit) =
        action(block = { sharedGroups.addRoles(group, roles) }, completed = saved)

    fun editSharedRole(group: SharedGroup, member: SharedGroupMember, field: String, value: Any) =
        action(block = { sharedGroups.editRole(group, member, field, value) })

    fun manageShared(group: SharedGroup, member: SharedGroupMember, operation: SharedMemberAction) =
        action(block = { sharedGroups.manage(group, member, operation) })

    fun requestSharedDissolution(id: String, show: (JSONObject) -> Unit) {
        var response = JSONObject()
        action(block = { response = sharedGroups.confirmation(id) }, completed = { show(response) })
    }

    fun dissolveShared(id: String, confirmation: String) =
        action(block = { sharedGroups.dissolve(id, confirmation) })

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

    internal suspend fun setMemoryAccess(scope: MemoryReadScope, sourceId: String, allowed: Boolean) {
        withContext(Dispatchers.IO) { memory.setAccess(scope = scope, sourceId = sourceId, allowed = allowed) }
        refresh()
    }

    private suspend fun sync(expected: Session, notifiedCursor: Long? = null) {
        val changed =
            withContext(Dispatchers.IO) {
                accounts.requireCurrent(expected)
                if (notifiedCursor != null && notifiedCursor <= accounts.local.cursor(expected)) {
                    return@withContext false
                }
                accounts.pullEvents(expected)
                true
            }
        if (changed) refresh()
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
