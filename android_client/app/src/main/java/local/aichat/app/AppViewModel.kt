package local.aichat.app

import android.app.Application
import android.database.sqlite.SQLiteException
import android.net.Network
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.aichat.data.*
import local.aichat.platform.DefaultNetwork
import local.aichat.platform.MessageNotifications
import org.json.JSONArray
import org.json.JSONObject

/** 页面消费账号状态、聊天投影和当前输入提示。 */
data class AppState(
    val initialized: Boolean = false,
    val signedIn: Boolean = false,
    val identityKey: String = "",
    val profile: Profile? = null,
    val address: String = "",
    val busy: Boolean = false,
    val connected: Boolean = false,
    val error: String? = null,
    val chat: ChatData = ChatData(),
    val momentDraft: MomentDraft? = null,
    val typing: Set<String> = emptySet(),
    val alerts: AlertSettings = AlertSettings(),
    val pendingAlerts: List<MessageAlert> = emptyList(),
    val followingConversation: String? = null,
)

/** 应用状态集中协调连接，业务指令由账号和聊天 Repository 承担。 */
class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val network = DefaultNetwork(application)
    internal val notifications = MessageNotifications(application, MainActivity::class.java)
    private val alerts = MessageAlerts(application.getSharedPreferences("message_alerts", Application.MODE_PRIVATE))
    private val remote = RemoteApi()
    private val accounts = AccountRepository(local = LocalStore(application), remote = remote)
    private val chats = ChatRepository(accounts = accounts)
    private val sharedGroups = SharedGroupRepository(accounts = accounts)
    private val history = ChatHistory(accounts)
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
    private val outboxWake = Channel<Unit>(Channel.CONFLATED)
    private val pendingDrafts = mutableMapOf<Pair<String, String>, ChatDraft>()
    private val submissions = mutableMapOf<Pair<String, String>, Job>()
    private val mutable = MutableStateFlow(AppState())
    val state = mutable.asStateFlow()
    private var connection: Job? = null
    private var networkWatch: Job? = null
    private var lastNetwork: Network? = null
    private var sending: Job? = null
    private var foreground = false
    private var timezoneRefresh = true

    init {
        viewModelScope.launch {
            accounts.identityChanges.collect { error ->
                connection?.cancel()
                refresh()
                mutable.update { it.copy(connected = false, typing = emptySet(), error = error.message) }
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
                            chats.cached(session) to session?.let(moments::draft),
                        )
                    }
                }
            if (accounts.session != session) return@withLock
            val identity = identity(session)
            val drafts = pendingDrafts.entries.fold(data.first.drafts) { current, (key, draft) ->
                if (key.first == identity) current.withDraft(key.second, draft) else current
            }
            val previous = mutable.value
            mutable.update {
                val sameAccount = session != null && it.identityKey == identity
                val settings = if (sameAccount) it.alerts else alerts.settings(identity)
                val pending = if (foreground && sameAccount && it.initialized) {
                    val candidates = alerts.candidates(it.chat, data.first, checkNotNull(session).accountId, settings)
                    (it.pendingAlerts + candidates).groupBy(MessageAlert::conversationId)
                        .values.map { batch -> batch.maxBy(MessageAlert::sequence) }
                } else {
                    emptyList()
                }
                it.copy(
                    initialized = true,
                    signedIn = session != null,
                    identityKey = identity,
                    profile = profile,
                    address = address,
                    chat = data.first.copy(drafts = drafts),
                    momentDraft = data.second,
                    alerts = settings,
                    pendingAlerts = pending,
                    followingConversation = it.followingConversation.takeIf { sameAccount },
                )
            }
            if (!previous.initialized || previous.identityKey != identity ||
                previous.chat.conversations !== data.first.conversations ||
                previous.chat.contacts !== data.first.contacts
            ) {
                notifications.reconcile(identity, data.first.visibleConversations, mutable.value.alerts.muted)
            }
        }

    fun resume() {
        foreground = true
        accounts.revalidate()
        timezoneRefresh = true
        lastNetwork = network.active
        networkWatch = viewModelScope.launch {
            network.changes().conflate().collect { current ->
                val previous = lastNetwork
                lastNetwork = current
                if (previous != current) {
                    accounts.revalidate()
                    connection?.cancelAndJoin()
                    mutable.update { it.copy(connected = false, typing = emptySet()) }
                    startConnection()
                }
            }
        }
        startConnection()
    }

    fun pause() {
        foreground = false
        networkWatch?.cancel()
        connection?.cancel()
        mutable.update { it.copy(connected = false, typing = emptySet(), pendingAlerts = emptyList()) }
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
                pendingAlerts = it.pendingAlerts.filterNot { alert -> muted && alert.conversationId == conversationId },
            )
        }
    }

    fun clearAlerts(messageIds: Set<String>) {
        mutable.update { it.copy(pendingAlerts = it.pendingAlerts.filterNot { alert -> alert.messageId in messageIds }) }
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

    fun uploadMedia(
        kind: String,
        source: () -> MediaInput,
        settled: (Boolean) -> Unit = {},
        uploaded: (MediaAsset) -> Unit,
    ) {
        var result: MediaAsset? = null
        var sent = false
        action(
            block = { result = media.upload(kind, source()) },
            completed = {
                uploaded(result!!)
                sent = true
            },
            settled = { settled(sent) },
        )
    }

    suspend fun stickerCatalog(): List<MediaAsset> = withContext(Dispatchers.IO) { media.stickers() }

    suspend fun assetFile(asset: MediaAsset): File = withContext(Dispatchers.IO) { media.file(asset) }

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
            if (saved) flushMessages()
        }
    }

    private suspend fun failed(
        error: Exception,
        expected: Session? = accounts.session,
        connectionLost: Boolean = error is IOException && error !is ApiException,
    ) {
        if (error is ApiException && error.status == 401) {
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
                is ConnectionConfiguration -> error.message
                is IllegalArgumentException -> error.message
                is IOException -> "连接失败，请检查服务器地址和网络"
                else -> throw error
            }
        val disconnected = connectionLost || (error is ApiException && error.status == 401)
        mutable.update {
            if (disconnected) it.copy(error = message, connected = false, typing = emptySet())
            else it.copy(error = message)
        }
    }

    private fun action(
        block: suspend () -> Unit,
        completed: (() -> Unit)? = null,
        connectionChange: Boolean = false,
        settled: () -> Unit = {},
    ) {
        if (mutable.value.busy) {
            settled()
            return
        }
        mutable.update { it.copy(busy = true, error = null) }
        val expected = accounts.session
        viewModelScope.launch {
            if (connectionChange) {
                connection?.cancelAndJoin()
                connection = null
                mutable.update { it.copy(connected = false, typing = emptySet()) }
            }
            try {
                withContext(Dispatchers.IO) { block() }
                refresh()
                if (connectionChange || accounts.session === expected) completed?.invoke()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (connectionChange || accounts.session === expected) failed(error, expected = expected)
            } finally {
                mutable.update { it.copy(busy = false) }
                settled()
                startConnection()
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

    suspend fun findPerson(username: String): ContactLookup {
        val result = withContext(Dispatchers.IO) { chats.findPerson(username) }
        refresh()
        return result
    }

    fun requestContact(peerId: String, requestId: String, saved: () -> Unit) =
        action(block = { chats.requestContact(peerId, requestId) }, completed = saved)

    fun acceptContact(requestId: String, saved: () -> Unit = {}) =
        action(block = { chats.acceptContact(requestId) }, completed = saved)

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
                    else JSONObject().put("config", config).put("remark", remark)
                result = if (roleId != null || presetId != null) {
                    chats.command(path = path, method = "PUT", body = body)
                } else {
                    chats.create(
                        path = path,
                        kind = if (isPreset) "preset" else "role",
                        body = body.put("id", requestId),
                    )
                }
            },
            completed = { saved(result.getString("id")) },
        )
    }

    fun contact(roleId: String, active: Boolean) =
        action(
            block = {
                chats.command(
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
                chats.command(
                    "/v1/roles/$roleId/revoke",
                    "POST",
                    JSONObject().put("confirmation_id", token),
                )
            }
        )

    fun deletePreset(id: String) = action(block = { chats.command("/v1/presets/$id", "DELETE") })

    fun defaults(prepare: String, reply: String, saved: () -> Unit) =
        action(
            block = {
                chats.command(
                    "/v1/defaults",
                    "PUT",
                    JSONObject().put("prepare_model", prepare).put("reply_model", reply),
                )
            },
            completed = saved,
        )

    fun activityLimits(value: JSONObject, saved: () -> Unit) =
        action(
            block = { chats.command("/v1/activity-limits", "PUT", value) },
            completed = saved,
        )

    fun chatDraft(conversationId: String): ChatDraft = mutable.value.chat.drafts[conversationId] ?: ChatDraft()

    fun draft(conversationId: String, value: ChatDraft) {
        val session = accounts.session ?: return
        val updated = value.touched(after = chatDraft(conversationId).updatedAt)
        val identity = identity(session)
        val key = identity to conversationId
        pendingDrafts[key] = updated
        mutable.update { current ->
            if (current.identityKey == identity) {
                current.copy(chat = current.chat.copy(drafts = current.chat.drafts.withDraft(conversationId, updated)))
            } else current
        }
        localWrites.trySend {
            if (pendingDrafts[key] !== updated) return@trySend
            projection.withLock {
                try {
                    withContext(Dispatchers.IO) { accounts.local.saveDraft(session, conversationId, updated) }
                } finally {
                    if (pendingDrafts[key] === updated) pendingDrafts.remove(key)
                }
            }
        }
    }

    fun send(
        conversationId: String,
        text: String,
        links: MessageLinks = MessageLinks(),
        consumeDraft: Boolean = links.nudge == null,
        membershipId: String? = null,
        originalDraft: ChatDraft? = null,
        enqueued: (Boolean) -> Unit = {},
    ) {
        val session = accounts.session ?: return
        val id = UUID.randomUUID().toString()
        submitMessage(session, conversationId) {
            val committed = CompletableDeferred<Boolean>()
            localWrites.send {
                val saved = try {
                withContext(Dispatchers.IO) {
                    accounts.local.enqueue(
                        session = session, conversationId = conversationId, id = id, text = text,
                        links = links, consumeDraft = consumeDraft, membershipId = membershipId,
                        originalDraft = originalDraft,
                    )
                }
                    true
                } catch (_: SQLiteException) {
                    showError("消息未存入发件箱，请重试")
                    false
                }
                committed.complete(saved)
            }
            val saved = committed.await()
            if (saved) refresh()
            if (accounts.session == session) enqueued(saved)
            if (saved) flushMessages()
        }
    }

    fun retryMessage(id: String, membershipId: String? = null) {
        val session = accounts.session ?: return
        localWrites.trySend {
            withContext(Dispatchers.IO) { accounts.local.retryOutbox(session, id, membershipId) }
            refresh()
            flushMessages()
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
                draft = withContext(Dispatchers.IO) {
                    accounts.local.restoreDraft(session, message, expected.updatedAt.takeUnless { expected.isEmpty })
                }
                refresh()
            } finally {
                restored(draft?.takeIf { accounts.session === session && chatDraft(message.conversationId) == it })
            }
        }
    }

    private fun flushMessages() {
        if (!foreground) return
        val session = accounts.session ?: return
        if (sending?.isActive == true) {
            outboxWake.trySend(Unit)
            return
        }
        sending =
            viewModelScope.launch {
                var failures = 0
                try {
                    while (foreground && accounts.session === session) {
                        try {
                            val wait = withContext(Dispatchers.IO) { outbox.flush(session) }
                            refresh()
                            if (wait == null) break
                            withTimeoutOrNull(wait) { outboxWake.receive() }
                        } catch (error: IOException) {
                            if (error is SessionChanged) {
                                if (accounts.session == null) failed(error, session)
                                break
                            }
                            if (error is ApiException && error.status == 401) {
                                failed(error, session)
                                break
                            }
                            accounts.revalidate()
                            refresh()
                            failures = (failures + 1).coerceAtMost(5)
                            delay(retryDelay(failures))
                        }
                    }
                } finally {
                    sending = null
                    refresh()
                    if (mutable.value.chat.outbox.any { it.status == "pending" }) flushMessages()
                }
            }
    }

    fun markRead(conversationId: String, seq: Long) {
        val expected = accounts.session ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    accounts.command(
                        expected, "/v1/conversations/$conversationId/read", "PUT", JSONObject().put("seq", seq),
                    )
                    accounts.pullAfterWrite(expected)
                }
                refresh()
            } catch (error: IOException) {
                if (error is ApiException && error.status == 401 && accounts.session === expected) {
                    failed(error, expected)
                }
            }
        }
    }

    fun retryReply(conversationId: String, roleId: String? = null) =
        action(block = {
            val role = roleId?.let { "?role_id=$it" }.orEmpty()
            chats.command("/v1/conversations/$conversationId/retry$role", "POST")
        })

    fun saveMomentDraft(draft: MomentDraft?, settled: (Boolean) -> Unit) {
        val session = accounts.session ?: return
        localWrites.trySend {
            try {
                val omitted = withContext(Dispatchers.IO) { moments.saveDraft(session, draft) }
                refresh()
                if (accounts.session !== session) return@trySend
                settled(true)
                if (omitted > 0) showError("$omitted 张图片无法读取，已保留其余草稿")
            } catch (error: IOException) {
                showError(error.message ?: "草稿保存失败")
                settled(false)
            }
        }
    }

    fun publishMoment(
        id: String,
        text: String,
        audience: Set<String>?,
        images: List<Pair<String, () -> MediaInput>>,
        saved: () -> Unit,
    ) {
        val session = accounts.session ?: return
        action(
            block = { moments.publish(session = session, id = id, text = text, audience = audience, images = images) },
            completed = { if (accounts.session === session) saved() },
        )
    }

    fun momentLike(id: String, liked: Boolean) =
        action(block = { moments.like(postId = id, liked = liked) })

    fun momentComment(
        postId: String,
        id: String,
        text: String,
        replyTo: String?,
        mentions: Set<String>,
        saved: () -> Unit,
    ) = action(
        block = { moments.comment(postId = postId, id = id, text = text, replyTo = replyTo, mentions = mentions) },
        completed = saved,
    )

    suspend fun momentMentionable(postId: String): Set<String> =
        withContext(Dispatchers.IO) { moments.mentionable(postId) }

    fun createGroup(requestId: String, title: String, roles: Set<String>, saved: (String) -> Unit) {
        var groupId = ""
        action(
            block = {
                groupId =
                    chats
                        .create(
                            path = "/v1/groups",
                            kind = "group",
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
                chats.command(
                    "/v1/groups/$id/members",
                    "PUT",
                    JSONObject().put("role_ids", JSONArray(roles.toList())),
                )
            },
            completed = saved,
        )

    fun groupField(id: String, field: String, value: String) =
        action(block = { chats.command("/v1/groups/$id", "PATCH", JSONObject().put(field, value)) })

    fun groupAutonomy(id: String, enabled: Boolean) =
        action(
            block = {
                chats.command("/v1/groups/$id", "PATCH", JSONObject().put("allow_autonomy", enabled))
            },
        )

    fun groupNickname(id: String, roleId: String, value: String) =
        action(
            block = {
                chats.command(
                    "/v1/groups/$id/members/$roleId/nickname",
                    "PUT",
                    JSONObject().put("nickname", value),
                )
            }
        )

    fun groupActive(id: String, active: Boolean) =
        action(
            block = {
                chats.command(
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
                chats.command(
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

    fun editSharedRole(groupId: String, member: SharedGroupMember, field: String, value: Any) =
        action(block = { sharedGroups.editRole(groupId, member, field, value) })

    fun manageShared(group: SharedGroup, member: SharedGroupMember, operation: SharedMemberAction) =
        action(block = { sharedGroups.manage(group, member, operation) })

    fun requestSharedDissolution(id: String, show: (JSONObject) -> Unit) {
        var response = JSONObject()
        action(block = { response = sharedGroups.confirmation(id) }, completed = { show(response) })
    }

    fun dissolveShared(id: String, confirmation: String) =
        action(block = { sharedGroups.dissolve(id, confirmation) })

    suspend fun cachedChatHead(id: String, scope: String, anchor: String?, cutoff: Long?): MessageWindow? =
        withContext(Dispatchers.IO) { history.cachedHead(id, scope, anchor, cutoff) }

    suspend fun cachedSearchMessages(id: String?, scopes: Map<String, String>): List<ChatMessage> =
        withContext(Dispatchers.IO) { history.cachedSearch(id, scopes) }

    suspend fun chatHistory(
        id: String, scope: String, before: Long? = null, after: Long? = null, anchor: String? = null,
    ): MessageWindow = withContext(Dispatchers.IO) { history.history(id, scope, before, after, anchor) }

    suspend fun searchMessages(id: String?, query: String, before: Long?): MessageSearch =
        withContext(Dispatchers.IO) { history.search(id, query, before) }

    suspend fun sharedAvatar(groupId: String, avatarId: String): String =
        withContext(Dispatchers.IO) { sharedGroups.avatar(groupId, avatarId) }

    suspend fun memoryPage(
        roleId: String,
        query: String,
        before: Long? = null,
        conversationId: String? = null,
        start: Instant? = null,
        end: Instant? = null,
    ): MemoryPageData =
        withContext(Dispatchers.IO) {
            memory.page(
                roleId = roleId,
                query = query,
                before = before,
                conversationId = conversationId,
                start = start,
                end = end,
            )
        }

    suspend fun memoryNearby(
        roleId: String,
        messageId: String,
        conversationId: String?,
    ): List<MemoryRecord> =
        withContext(Dispatchers.IO) {
            memory.nearby(roleId = roleId, messageId = messageId, conversationId = conversationId)
        }

    suspend fun memorySources(roleId: String): List<MemorySource> =
        withContext(Dispatchers.IO) { memory.sources(roleId = roleId) }

    fun setMemoryAccess(roleId: String, sourceId: String, allowed: Boolean, saved: () -> Unit) =
        action(block = { memory.setAccess(roleId, sourceId, allowed) }, completed = saved)

    private suspend fun sync(expected: Session, notifiedCursor: Long? = null) {
        val changed =
            withContext(Dispatchers.IO) {
                accounts.requireCurrent(expected)
                if (notifiedCursor != null) {
                    if (notifiedCursor <= accounts.local.cursor(expected)) return@withContext false
                    accounts.pullEvents(expected)
                } else {
                    accounts.sync(expected)
                    if (timezoneRefresh) {
                        val timezone = ZoneId.systemDefault().id
                        if (timezone in ZoneId.getAvailableZoneIds() &&
                            accounts.local.cache(expected).profile?.timezone != timezone
                        ) {
                            accounts.update(changes = JSONObject().put("timezone", timezone), expected = expected)
                        }
                        timezoneRefresh = false
                    }
                    chats.syncDefaults(expected)
                }
                true
            }
        if (!changed) return
        refresh()
        flushMessages()
    }

    private fun retryDelay(failures: Int) =
        (1000L shl failures).coerceAtMost(30_000L) + Random.nextLong(0, 700)

    private fun startConnection() {
        if (
            !foreground ||
                mutable.value.busy ||
                accounts.session == null ||
                connection?.isActive == true
        )
            return
        connection =
            viewModelScope.launch {
                var failures = 0
                while (isActive && accounts.session != null) {
                    val expected = accounts.session ?: break
                    try {
                        sync(expected)
                        accounts.requireCurrent(expected)
                        accounts.changes(expected).collect { notice ->
                            accounts.requireCurrent(expected)
                            val values = notice.optJSONArray("typing")
                            val typing =
                                if (values == null) emptySet()
                                else (0 until values.length()).map { values.getString(it) }.toSet()
                            mutable.update { it.copy(typing = typing) }
                            sync(expected, notifiedCursor = notice.getLong("cursor"))
                            failures = 0
                            mutable.update { it.copy(connected = true) }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: IOException) {
                        if (error is SessionChanged) {
                            if (accounts.session == null) failed(error, expected, connectionLost = true)
                            break
                        }
                        if ((error is ApiException && error.status == 401) || error is ConnectionConfiguration) {
                            failed(error, expected, connectionLost = true)
                            break
                        }
                        accounts.revalidate()
                        mutable.update { it.copy(connected = false, typing = emptySet()) }
                        failures = (failures + 1).coerceAtMost(5)
                        delay(retryDelay(failures))
                    } catch (error: IllegalArgumentException) {
                        failed(error, connectionLost = true)
                        break
                    }
                }
            }
    }
}
