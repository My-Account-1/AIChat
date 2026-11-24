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
import local.aichat.data.ChatHistory
import local.aichat.data.ChatMessage
import local.aichat.data.HistoryAccess
import local.aichat.data.HistoryChanged
import local.aichat.data.HistoryReadScope
import local.aichat.data.ProjectionChanged
import local.aichat.data.ProjectionScope
import local.aichat.data.RequestDisposition
import local.aichat.data.requestDisposition
import org.json.JSONObject

/** 每段会话关系保留待确认的最高已读位置，暂时失败后继续提交。 */
internal class ReadReceipts(
    private val scope: CoroutineScope,
    private val accounts: AccountRepository,
    private val history: ChatHistory,
    private val connection: ConnectionCoordinator,
    private val access: (String) -> HistoryAccess?,
    private val refresh: suspend () -> Unit,
) {
    private data class Target(val read: HistoryReadScope, val id: String) {
        val range get() = read.ranges.getValue(id)
    }
    private data class Position(val id: String, val seq: Long)
    private class Pending(var position: Position)
    private val pending = mutableMapOf<Target, Pending>()

    fun submit(read: HistoryReadScope, id: String, message: ChatMessage) {
        val target = Target(read, id)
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
        val session = target.read.account.session
        var projection: ProjectionScope? = null
        var failures = 0
        while (accounts.session === session && access(target.id) == target.range) {
            connection.state.first { it.httpReady || accounts.session !== session }
            if (accounts.session !== session || access(target.id) != target.range) return
            val position = request.position
            try {
                withContext(Dispatchers.IO) {
                    val baseline = projection ?: history.readReceiptScope(target.read, target.id).also { projection = it }
                    accounts.projectionCommand(
                        scope = baseline,
                        path = "/v1/conversations/" + target.id + "/read",
                        method = "PUT",
                        body = JSONObject().put("message_id", position.id)
                            .put("membership_id", target.range.generation ?: JSONObject.NULL),
                    ) { history.confirmRead(target.read, target.id, it) }
                    accounts.pullAfterWrite(session)
                }
                refresh()
                if (position == request.position) return
                failures = 0
            } catch (error: IOException) {
                if (error is HistoryChanged || error is ProjectionChanged) return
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
