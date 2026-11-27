package local.aichat.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.aichat.data.Session

/** 同一账号内，需要等前一笔操作完成的业务对象。 */
sealed interface ActionTarget {
    data object Profile : ActionTarget
    data object ModelDefaults : ActionTarget
    data object ActivityLimits : ActionTarget
    data object MomentEditor : ActionTarget
    data object Stickers : ActionTarget
    data class Contact(val id: String) : ActionTarget
    data class Role(val id: String) : ActionTarget
    data class Preset(val id: String) : ActionTarget
    data class Group(val id: String) : ActionTarget
    data class Moment(val id: String) : ActionTarget
    data class Reply(val conversationId: String) : ActionTarget
}

internal fun DestructiveAction.target(id: String): ActionTarget = when (this) {
    DestructiveAction.RevokeRole -> ActionTarget.Role(id)
    DestructiveAction.DissolveGroup, DestructiveAction.DissolveSharedGroup -> ActionTarget.Group(id)
}

/** 同一业务对象可由多个入口操作，回退和提示只交回本次发起页面。 */
internal class ActionOrigin(val entryKey: String, val isCurrent: () -> Boolean)

/** 一笔写入独占自己的凭据，结束时交还同一个登记项。 */
class ActionOwner internal constructor(internal val session: Session)

class ActionError internal constructor(internal val origin: ActionOrigin, val message: String)

/** 主线程登记前台写入，账号切换和页面导航与登记共用执行顺序。 */
internal class AppActions(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<AppState>,
    private val currentSession: () -> Session?,
    private val refresh: suspend (Session) -> Unit,
    private val failed: suspend (Session, ActionOrigin, Exception) -> Unit,
) {
    fun submit(
        target: ActionTarget,
        origin: ActionOrigin,
        expected: Session? = currentSession(),
        completed: (() -> Unit)? = null,
        committed: (() -> Unit)? = null,
        settled: () -> Unit = {},
        block: suspend (Session) -> Unit,
    ): Boolean {
        val current = state.value
        if (expected == null || currentSession() !== expected || !origin.isCurrent() ||
            current.connectionBusy || current.activeActions[target]?.session === expected
        ) {
            settled()
            return false
        }
        val owner = ActionOwner(session = expected)
        state.update { it.copy(activeActions = it.activeActions + (target to owner)) }
        scope.launch {
            try {
                try {
                    withContext(Dispatchers.IO) { block(expected) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (currentSession() === expected) failed(expected, origin, error)
                    return@launch
                }
                if (currentSession() === expected) refresh(expected)
                if (currentSession() === expected) {
                    committed?.invoke()
                    if (origin.isCurrent()) completed?.invoke()
                }
            } finally {
                state.update {
                    if (it.activeActions[target] === owner) it.copy(activeActions = it.activeActions - target)
                    else it
                }
                settled()
            }
        }
        return true
    }
}
