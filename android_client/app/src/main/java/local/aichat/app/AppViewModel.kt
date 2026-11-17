package local.aichat.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.time.ZoneId
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.aichat.data.*
import org.json.JSONObject

/** 页面消费账号状态、聊天投影和当前输入提示。 */
data class AppState(
    val signedIn: Boolean = false,
    val identityKey: String = "",
    val profile: Profile? = null,
    val address: String = "",
    val busy: Boolean = false,
    val connected: Boolean = false,
    val error: String? = null,
    val chat: ChatData = ChatData(),
    val typing: Set<String> = emptySet(),
)

/** 应用状态集中协调连接，业务指令由账号和聊天 Repository 承担。 */
class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val accounts = AccountRepository(local = LocalStore(application))
    private val chats = ChatRepository(accounts = accounts)
    private val guard = Mutex()
    private val localWrites = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val mutable = MutableStateFlow(AppState())
    val state = mutable.asStateFlow()
    private var connection: Job? = null
    private var sending: Job? = null
    private var foreground = false
    private var timezoneRefresh = true

    init {
        refresh()
        viewModelScope.launch { for (write in localWrites) write() }
    }

    private fun identity(session: Session?) =
        session?.let { "${it.serverId}:${it.accountId}" }.orEmpty()

    private fun refresh() {
        mutable.update {
            it.copy(
                signedIn = accounts.session != null,
                identityKey = identity(accounts.session),
                profile = accounts.cached()?.profile,
                address = accounts.local.address,
                chat = chats.cached(),
            )
        }
    }

    fun resume() {
        foreground = true
        timezoneRefresh = true
        startConnection()
    }

    fun pause() {
        foreground = false
        connection?.cancel()
        mutable.update { it.copy(connected = false, typing = emptySet()) }
    }

    fun clearError() {
        mutable.update { it.copy(error = null) }
    }

    private fun failed(error: Exception) {
        if (error is ApiException && error.status == 401) accounts.forgetSession()
        refresh()
        val message =
            when (error) {
                is ApiException -> error.message
                is IllegalArgumentException -> error.message
                is IOException -> "连接失败，请检查服务器地址和网络"
                else -> throw error
            }
        mutable.update { it.copy(error = message, connected = false, typing = emptySet()) }
    }

    private fun action(block: () -> Unit, completed: (() -> Unit)? = null) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            connection?.cancelAndJoin()
            connection = null
            try {
                withContext(Dispatchers.IO) { guard.withLock { block() } }
                refresh()
                completed?.invoke()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failed(error)
            } finally {
                mutable.update { it.copy(busy = false) }
                startConnection()
            }
        }
    }

    fun selectServer(address: String) = action(block = { accounts.selectServer(address) })

    fun login(username: String, password: String) =
        action(
            block = {
                accounts.login(username = username, password = password)
                val timezone = ZoneId.systemDefault().id
                if (accounts.cached()?.profile?.timezone != timezone)
                    accounts.update(JSONObject().put("timezone", timezone))
                chats.syncDefaults()
            }
        )

    fun nickname(value: String) =
        action(block = { accounts.update(JSONObject().put("nickname", value.trim())) })

    fun avatar(load: () -> String) =
        action(block = { accounts.update(JSONObject().put("avatar", load())) })

    fun logout() = action(block = { accounts.logout() })

    fun saveCharacter(
        config: JSONObject,
        remark: String,
        roleId: String?,
        presetId: String?,
        isPreset: Boolean,
        saved: (String) -> Unit,
    ) {
        var result = JSONObject()
        action(
            block = {
                val path =
                    if (isPreset) "/v1/presets" + (presetId?.let { "/$it" } ?: "")
                    else "/v1/roles" + (roleId?.let { "/$it" } ?: "")
                val method = if (roleId != null || presetId != null) "PUT" else "POST"
                result =
                    chats.command(
                        path,
                        method,
                        if (isPreset) config
                        else JSONObject().put("config", config).put("remark", remark),
                    )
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

    fun draft(conversationId: String, value: String) {
        val session = accounts.session ?: return
        localWrites.trySend {
            withContext(Dispatchers.IO) { accounts.local.saveDraft(session, conversationId, value) }
            mutable.update { current ->
                if (current.identityKey == identity(session)) {
                    val drafts = current.chat.drafts
                    current.copy(
                        chat =
                            current.chat.copy(
                                drafts =
                                    if (value.isBlank()) drafts - conversationId
                                    else drafts + (conversationId to value)
                            )
                    )
                } else {
                    current
                }
            }
        }
    }

    fun send(conversationId: String, text: String) {
        val session = accounts.session ?: return
        val id = UUID.randomUUID().toString()
        localWrites.trySend {
            withContext(Dispatchers.IO) {
                accounts.local.enqueue(session, conversationId, id, text)
            }
            refresh()
            flushMessages()
        }
    }

    fun retryMessage(id: String) {
        val session = accounts.session ?: return
        localWrites.trySend {
            withContext(Dispatchers.IO) { accounts.local.outboxStatus(session, id, "pending") }
            refresh()
            flushMessages()
        }
    }

    private fun flushMessages() {
        if (sending?.isActive == true || accounts.session == null) return
        sending =
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) { guard.withLock { chats.flushOutbox() } }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: IOException) {
                    if (error is ApiException && error.status == 401) failed(error)
                } finally {
                    sending = null
                    refresh()
                    if (mutable.value.chat.outbox.any { it.status == "pending" }) flushMessages()
                }
            }
    }

    fun markRead(conversationId: String, seq: Long) {
        val expected = identity(accounts.session)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    guard.withLock {
                        if (accounts.session != null && identity(accounts.session) == expected)
                            chats.command(
                                "/v1/conversations/$conversationId/read",
                                "PUT",
                                JSONObject().put("seq", seq),
                            )
                    }
                }
                refresh()
            } catch (error: IOException) {
                mutable.update { it.copy(connected = false) }
            }
        }
    }

    fun retryReply(conversationId: String) =
        action(block = { chats.command("/v1/conversations/$conversationId/retry", "POST") })

    private suspend fun sync() {
        withContext(Dispatchers.IO) {
            guard.withLock {
                accounts.sync()
                if (timezoneRefresh) {
                    timezoneRefresh = false
                    val timezone = ZoneId.systemDefault().id
                    if (accounts.cached()?.profile?.timezone != timezone)
                        accounts.update(JSONObject().put("timezone", timezone))
                }
                chats.syncDefaults()
            }
        }
        refresh()
        flushMessages()
    }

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
                    try {
                        sync()
                        mutable.update { it.copy(connected = true, error = null) }
                        accounts.changes().collect { notice ->
                            val values = notice.optJSONArray("typing")
                            val typing =
                                if (values == null) emptySet()
                                else (0 until values.length()).map { values.getString(it) }.toSet()
                            mutable.update { it.copy(typing = typing) }
                            if (notice.getLong("cursor") > (accounts.cached()?.cursor ?: 0)) sync()
                            failures = 0
                            mutable.update { it.copy(connected = true, error = null) }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: IOException) {
                        if (error is ApiException && error.status in listOf(401, 409)) {
                            failed(error)
                            break
                        }
                        mutable.update { it.copy(connected = false, typing = emptySet()) }
                        failures = (failures + 1).coerceAtMost(5)
                        delay((1000L shl failures).coerceAtMost(30000L) + Random.nextLong(0, 700))
                    }
                }
            }
    }
}
