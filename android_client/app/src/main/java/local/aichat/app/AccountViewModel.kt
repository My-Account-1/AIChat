package local.aichat.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.aichat.data.AccountRepository
import local.aichat.data.ApiException
import local.aichat.data.LocalStore
import local.aichat.data.Profile
import org.json.JSONObject

/** 页面只消费此状态，连接与缓存由账号 Module 管理。 */
data class AccountState(
    val signedIn: Boolean = false,
    val profile: Profile? = null,
    val address: String = "",
    val busy: Boolean = false,
    val connected: Boolean = false,
    val error: String? = null,
)

/** 将前台连接生命周期与串行账号操作集中在一处。 */
class AccountViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = AccountRepository(local = LocalStore(application))
    private val mutable =
        MutableStateFlow(
            AccountState(
                signedIn = repository.session != null,
                profile = repository.cached()?.profile,
                address = repository.local.address,
            )
        )
    val state = mutable.asStateFlow()
    private var connection: Job? = null
    private var foreground = false

    fun resume() {
        foreground = true
        startConnection()
    }

    fun pause() {
        foreground = false
        connection?.cancel()
        mutable.update { it.copy(connected = false) }
    }

    fun clearError() {
        mutable.update { it.copy(error = null) }
    }

    private fun refresh() {
        mutable.update {
            it.copy(
                signedIn = repository.session != null,
                profile = repository.cached()?.profile,
                address = repository.local.address,
            )
        }
    }

    private fun failed(error: Exception) {
        if (error is ApiException && error.status == 401) repository.forgetSession()
        refresh()
        val message =
            when (error) {
                is ApiException -> error.message
                is IllegalArgumentException -> error.message
                is IOException -> "连接失败，请检查服务器地址和网络"
                else -> "请求未完成，请重试"
            }
        mutable.update { it.copy(error = message, connected = false) }
    }

    private fun action(block: () -> Unit) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            connection?.cancelAndJoin()
            connection = null
            try {
                withContext(Dispatchers.IO) { block() }
                refresh()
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

    fun selectServer(address: String) = action { repository.selectServer(address) }

    fun login(username: String, password: String) = action {
        repository.login(username = username, password = password)
        val timezone = ZoneId.systemDefault().id
        if (repository.cached()?.profile?.timezone != timezone) {
            repository.update(JSONObject().put("timezone", timezone))
        }
    }

    fun nickname(value: String) = action {
        repository.update(JSONObject().put("nickname", value.trim()))
    }

    fun avatar(load: () -> String) = action {
        repository.update(JSONObject().put("avatar", load()))
    }

    fun logout() = action { repository.logout() }

    private fun startConnection() {
        if (
            !foreground ||
                mutable.value.busy ||
                repository.session == null ||
                connection?.isActive == true
        )
            return
        connection =
            viewModelScope.launch {
                var failures = 0
                while (isActive && repository.session != null) {
                    try {
                        withContext(Dispatchers.IO) { repository.sync() }
                        refresh()
                        mutable.update { it.copy(connected = true, error = null) }
                        repository.changes().collect {
                            withContext(Dispatchers.IO) { repository.sync() }
                            refresh()
                            failures = 0
                            mutable.update { it.copy(connected = true, error = null) }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (error is ApiException && error.status in listOf(401, 409)) {
                            failed(error)
                            break
                        }
                        mutable.update { it.copy(connected = false) }
                        failures = (failures + 1).coerceAtMost(5)
                        delay((1000L shl failures).coerceAtMost(30000L) + Random.nextLong(0, 700))
                    }
                }
            }
    }
}
