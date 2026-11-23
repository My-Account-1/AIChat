package local.aichat.app

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.aichat.data.AccountRepository
import local.aichat.data.ApiException
import local.aichat.data.HistoryAccess
import local.aichat.data.Session
import org.json.JSONObject

/** 每段会话关系保留待确认的最高已读位置，暂时失败后继续提交。 */
internal class ReadReceipts(
    private val scope: CoroutineScope,
    private val accounts: AccountRepository,
    private val connection: ConnectionCoordinator,
    private val access: (String) -> HistoryAccess?,
    private val refresh: suspend () -> Unit,
) {
    private data class Target(val session: Session, val id: String, val history: HistoryAccess)
    private class Pending(var position: Long)
    private val pending = mutableMapOf<Target, Pending>()

    fun submit(id: String, position: Long) {
        val session = accounts.session ?: return
        val history = access(id) ?: return
        val target = Target(session, id, history)
        pending[target]?.let {
            it.position = maxOf(it.position, position)
            return
        }
        val request = Pending(position)
        pending[target] = request
        scope.launch {
            try {
                deliver(target, request)
            } finally {
                pending.remove(target)
            }
        }
    }

    private suspend fun deliver(target: Target, request: Pending) {
        var failures = 0
        while (accounts.session === target.session && access(target.id) == target.history) {
            connection.state.first { it.httpReady || accounts.session !== target.session }
            if (accounts.session !== target.session || access(target.id) != target.history) return
            val position = request.position
            try {
                withContext(Dispatchers.IO) {
                    val receipt = accounts.command(
                        session = target.session,
                        path = "/v1/conversations/" + target.id + "/read",
                        method = "PUT",
                        body = JSONObject().put("seq", position)
                            .put("membership_id", target.history.generation ?: JSONObject.NULL),
                    )
                    accounts.commit(target.session) {
                        if (access(target.id) == target.history) {
                            accounts.local.confirmRead(target.session, receipt)
                        }
                    }
                    accounts.pullAfterWrite(target.session)
                }
                refresh()
                if (position == request.position) return
                failures = 0
            } catch (error: IOException) {
                if (error is ApiException && error.status !in 500..599 &&
                    error.status !in listOf(408, 425, 429)
                ) return
                failures = (failures + 1).coerceAtMost(5)
                delay(connectionRetryDelay(failures))
            }
        }
    }
}
