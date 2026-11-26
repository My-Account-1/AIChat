package local.aichat.app

import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTableLockedException
import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger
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

private val readReceiptLogger: Logger = Logger.getLogger("ReadReceipts")

private fun SQLiteException.isRetryableStorageFailure(): Boolean =
    this is SQLiteFullException ||
        this is SQLiteDatabaseLockedException ||
        this is SQLiteTableLockedException

/** 除常规可重试错误外，设备时钟偏差在用户校时后可由原会话继续补交。 */
private fun IOException.isRetryableReadReceiptError(): Boolean =
    requestDisposition() == RequestDisposition.Retry ||
        (this is ApiException && code == "device_time")

private fun logNonRetryableStorageError(stage: String, error: SQLiteException) {
    readReceiptLogger.log(
        Level.WARNING,
        "Read receipt $stage stopped after non-retryable storage error: ${error.javaClass.simpleName}",
    )
}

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
    private enum class RefreshOutcome { Refreshed, NewerPending, Stop }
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

    private suspend fun isSnapshotCurrent(target: Target): Boolean =
        withContext(Dispatchers.IO) {
            val session = target.read.account.session
            accounts.session === session && accounts.local.snapshotVersion(session) == target.read.snapshot
        }

    /** 已确认或 409 补收后的界面刷新；仅对可重试存储故障退避重刷，绝不重发旧位置。 */
    private suspend fun refreshUntilSettled(
        target: Target,
        request: Pending,
        handledPosition: Position,
    ): RefreshOutcome {
        val session = target.read.account.session
        fun hasNewer(): Boolean =
            request.position != handledPosition && request.position.seq >= handledPosition.seq

        var failures = 0
        while (accounts.session === session && access(target.id) == target.range) {
            try {
                if (failures > 0 && !isSnapshotCurrent(target)) return RefreshOutcome.Stop
                refresh()
                return if (hasNewer() && isSnapshotCurrent(target)) {
                    RefreshOutcome.NewerPending
                } else {
                    RefreshOutcome.Refreshed
                }
            } catch (error: SQLiteException) {
                if (!error.isRetryableStorageFailure()) {
                    logNonRetryableStorageError("refresh", error)
                    return RefreshOutcome.Stop
                }
                if (hasNewer()) {
                    return if (accounts.session === session && access(target.id) == target.range) {
                        RefreshOutcome.NewerPending
                    } else {
                        RefreshOutcome.Stop
                    }
                }
                failures = (failures + 1).coerceAtMost(5)
                delay(connectionRetryDelay(failures))
                if (hasNewer()) {
                    return if (accounts.session === session && access(target.id) == target.range) {
                        RefreshOutcome.NewerPending
                    } else {
                        RefreshOutcome.Stop
                    }
                }
            }
        }
        return RefreshOutcome.Stop
    }

    private suspend fun deliver(target: Target, request: Pending) {
        val session = target.read.account.session
        var projection: ProjectionScope? = null
        var failures = 0
        while (accounts.session === session && access(target.id) == target.range) {
            connection.state.first { it.httpReady || accounts.session !== session }
            if (accounts.session !== session || access(target.id) != target.range) return
            val position = request.position
            val confirmed = try {
                withContext(Dispatchers.IO) {
                    val baseline = history.readReceiptScope(target.read, target.id)
                    if (projection != null && projection != baseline) throw ProjectionChanged()
                    projection = baseline
                    accounts.projectionCommand(
                        scope = baseline,
                        path = "/v1/conversations/" + target.id + "/read",
                        method = "PUT",
                        body = JSONObject().put("message_id", position.id)
                            .put("membership_id", target.range.generation ?: JSONObject.NULL),
                    ) { history.confirmRead(target.read, target.id, it) }
                    accounts.pullAfterWrite(session)
                }
                true
            } catch (error: IOException) {
                if (error is HistoryChanged || error is ProjectionChanged) return
                if (error is ApiException && error.code == "read_position_changed") {
                    withContext(Dispatchers.IO) { accounts.pullAfterWrite(session) }
                    when (refreshUntilSettled(target, request, position)) {
                        RefreshOutcome.NewerPending -> {
                            projection = null
                            failures = 0
                            continue
                        }
                        RefreshOutcome.Refreshed, RefreshOutcome.Stop -> return
                    }
                }
                if (!error.isRetryableReadReceiptError()) return
                failures = (failures + 1).coerceAtMost(5)
                delay(connectionRetryDelay(failures))
                false
            } catch (error: SQLiteException) {
                if (!error.isRetryableStorageFailure()) {
                    logNonRetryableStorageError("confirm", error)
                    return
                }
                projection = null
                failures = (failures + 1).coerceAtMost(5)
                delay(connectionRetryDelay(failures))
                false
            }
            if (!confirmed) continue
            when (refreshUntilSettled(target, request, position)) {
                RefreshOutcome.NewerPending -> {
                    projection = null
                    failures = 0
                }
                RefreshOutcome.Refreshed, RefreshOutcome.Stop -> return
            }
        }
    }
}
