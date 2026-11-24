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
import local.aichat.data.ChatMessage
import local.aichat.data.HistoryAccess
import local.aichat.data.ProjectionChanged
import local.aichat.data.ProjectionScope
import local.aichat.data.RequestDisposition
import local.aichat.data.requestDisposition
import org.json.JSONObject

/** 每段会话关系保留待确认的最高已读位置，暂时失败后继续提交。 */
internal class ReadReceipts(
    private val scope: CoroutineScope,
    private val accounts: AccountRepository,
    private val connection: ConnectionCoordinator,
    private val access: (String) -> HistoryAccess?,
    private val refresh: suspend () -> Unit,
) {
    private data class Target(val projection: ProjectionScope, val id: String, val history: HistoryAccess)
    private data class Position(val id: String, val seq: Long)
    private class Pending(var position: Position)
    private val pending = mutableMapOf<Target, Pending>()

    fun submit(id: String, message: ChatMessage) {
        val session = accounts.session ?: return
        val history = access(id) ?: return
        val target = Target(accounts.projectionScope(session), id, history)
        val position = Position(message.id, message.seq)
        pending[target]?.let {
            if (position.seq >= it.position.seq) it.position = position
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
        val session = target.projection.session
        var failures = 0
        while (accounts.session === session && access(target.id) == target.history) {
            connection.state.first { it.httpReady || accounts.session !== session }
            if (accounts.session !== session || access(target.id) != target.history) return
            val position = request.position
            try {
                withContext(Dispatchers.IO) {
                    accounts.projectionCommand(
                        scope = target.projection,
                        path = "/v1/conversations/" + target.id + "/read",
                        method = "PUT",
                        body = JSONObject().put("message_id", position.id)
                            .put("membership_id", target.history.generation ?: JSONObject.NULL),
                    ) { accounts.local.confirmRead(session, it, target.history.generation) }
                    accounts.pullAfterWrite(session)
                }
                refresh()
                if (position == request.position) return
                failures = 0
            } catch (error: IOException) {
                if (error is ProjectionChanged) return
                if (error is ApiException && error.code == "read_position_changed") {
                    withContext(Dispatchers.IO) { accounts.pullAfterWrite(session) }
                    refresh()
                    return
                }
                if (error.requestDisposition() != RequestDisposition.Retry) return
                failures = (failures + 1).coerceAtMost(5)
                delay(connectionRetryDelay(failures))
            }
        }
    }
}
