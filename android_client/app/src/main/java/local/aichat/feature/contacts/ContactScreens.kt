package local.aichat.feature.contacts

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.isActive
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.AccountScope
import local.aichat.data.ApiException
import local.aichat.data.ContactAction
import local.aichat.data.ContactChange
import local.aichat.data.ContactLookup
import local.aichat.data.HumanContact
import local.aichat.data.availableAction
import local.aichat.ui.*

@Composable
internal fun AddContactPage(find: () -> Unit, addRole: () -> Unit, back: () -> Unit) {
    Header(title = "添加好友", back = back)
    Spacer(Modifier.height(10.dp))
    SettingRow(title = "按账号查找", click = find)
    SettingRow(title = "添加 AI 好友", click = addRole)
}

/** 同名查询可重新提交，结果和操作归属本次登录中的具体提交。 */
private data class PersonQuery(val account: AccountScope, val username: String, val refresh: Int)

@Composable
internal fun FindPersonPage(
    state: AppState,
    model: AppViewModel,
    origin: ActionOrigin,
    back: () -> Unit,
    open: (String) -> Unit,
    initialAccount: String = "",
) {
    val account = state.accountScope ?: return
    var username by rememberSaveable(initialAccount) { mutableStateOf(initialAccount) }
    var searched by rememberSaveable(initialAccount) { mutableStateOf(initialAccount) }
    var refresh by rememberSaveable { mutableIntStateOf(0) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val lifetime = rememberCoroutineScope()
    val query = PersonQuery(account = account, username = searched, refresh = refresh)
    var result by remember(query) { mutableStateOf<Result<ContactLookup>?>(null) }
    fun isCurrentQuery() = lifetime.isActive && model.isCurrentAccount(query.account) &&
        query.username == searched && query.refresh == refresh
    fun useMatch(action: () -> Unit) {
        if (isCurrentQuery() && query.username == username.trim()) action()
    }
    LaunchedEffect(query) {
        if (query.username.isNotEmpty() && isCurrentQuery()) {
            val match = try {
                Result.success(model.findPerson(account = query.account, username = query.username))
            } catch (error: IOException) {
                Result.failure(error)
            } catch (error: SQLiteException) {
                Result.failure(error)
            }
            if (isCurrentQuery()) result = match
        }
    }
    Header(title = "按账号查找", back = back)
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())) {
        Column(Modifier.padding(20.dp)) {
            Field(value = username, change = { username = it.take(64) }, label = "账号", enabled = !state.connectionBusy)
            Spacer(Modifier.height(12.dp))
            PrimaryButton(text = "查找", busy = false, enabled = username.isNotBlank() && !state.connectionBusy) {
                focus.clearFocus()
                keyboard?.hide()
                searched = username.trim()
                refresh++
            }
        }
        if (query.username.isNotEmpty() && query.username == username.trim() && isCurrentQuery()) {
            val match = result
            if (match == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else match.fold(
                onSuccess = { found ->
                    val contact = state.chat.contacts.firstOrNull { it.id == found.peer.id } ?: found.contact
                    val peer = contact?.peer ?: found.peer
                    var requestId by rememberSaveable(peer.id) { mutableStateOf(UUID.randomUUID().toString()) }
                    PersonRow(
                        name = contact?.displayName ?: peer.nickname,
                        avatar = peer.avatar,
                        detail = peer.username,
                        open = contact?.takeIf { it.visible }?.let { { useMatch { open(it.id) } } },
                        trailing = {
                            when (contact.availableAction()) {
                                ContactAction.Open -> TextButton(onClick = { useMatch { open(peer.id) } }) { Text("查看") }
                                ContactAction.Stopped -> Text("已停用", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                ContactAction.Accept -> TextButton(
                                    onClick = {
                                        useMatch {
                                            model.acceptContact(
                                                origin = origin,
                                                peerId = peer.id,
                                                requestId = checkNotNull(contact?.requestId),
                                                account = query.account,
                                            )
                                        }
                                    },
                                    enabled = !state.isBusy(ActionTarget.Contact(peer.id)),
                                ) { Text("同意") }
                                ContactAction.Pending -> Text("等待同意", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                ContactAction.Add -> TextButton(
                                    onClick = {
                                        useMatch {
                                            model.requestContact(
                                                origin = origin,
                                                peerId = peer.id,
                                                requestId = requestId,
                                                account = query.account,
                                            ) {
                                                requestId = UUID.randomUUID().toString()
                                            }
                                        }
                                    },
                                    enabled = !state.isBusy(ActionTarget.Contact(peer.id)),
                                ) { Text("添加好友") }
                            }
                        },
                    )
                },
                onFailure = { error ->
                    PageStatus(
                        when (error) {
                            is ApiException -> error.message ?: "查找失败，请重试"
                            is SQLiteException -> "本机存储写入失败，请重试"
                            else -> "查找失败，请重试"
                        }
                    )
                },
            )
        }
    }
}

@Composable
internal fun ContactRequestsPage(
    state: AppState,
    accept: (HumanContact) -> Unit,
    find: () -> Unit,
    back: () -> Unit,
) {
    Header(title = "新的朋友", back = back, actions = {
        TextButton(onClick = find) { Text("添加朋友") }
    })
    val requests = state.chat.contacts.filter { it.requestId != null }.sortedByDescending { it.incoming }
    if (requests.isEmpty()) PageStatus("暂无好友申请")
    else LazyColumn {
        items(requests, key = { it.id }) { contact ->
            PersonRow(name = contact.displayName, avatar = contact.peer.avatar, detail = contact.peer.username) {
                if (contact.incoming) TextButton(
                    onClick = { accept(contact) },
                    enabled = !state.isBusy(ActionTarget.Contact(contact.id)),
                ) { Text("同意") }
                else Text("等待同意", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun StoppedContactsPage(state: AppState, model: AppViewModel, origin: ActionOrigin, back: () -> Unit) {
    Header(title = "已停用的联系人", back = back)
    val stopped = state.chat.contacts.filter { it.stoppedByMe }.sortedBy { it.displayName }
    if (stopped.isEmpty()) PageStatus("暂无已停用联系人")
    else LazyColumn {
        items(stopped, key = { it.id }) { contact ->
            PersonRow(name = contact.displayName, avatar = contact.peer.avatar, detail = contact.peer.username) {
                TextButton(
                    onClick = { model.changeContact(origin, contact, ContactChange.Resume) },
                    enabled = !state.isBusy(ActionTarget.Contact(contact.id)),
                ) { Text("取消停用") }
            }
        }
    }
}

private data class PendingContactDelete(
    val intentId: String,
    val identityKey: String,
    val sessionId: String,
    val peerId: String,
    val friendshipId: String,
) {
    fun encode(): ArrayList<String> =
        arrayListOf(intentId, identityKey, sessionId, peerId, friendshipId)

    companion object {
        fun decode(values: List<String>?): PendingContactDelete? =
            if (values != null && values.size == 5) {
                PendingContactDelete(values[0], values[1], values[2], values[3], values[4])
            } else {
                null
            }
    }
}

@Composable
internal fun HumanProfilePage(
    contact: HumanContact,
    state: AppState,
    model: AppViewModel,
    origin: ActionOrigin,
    back: () -> Unit,
    chat: () -> Unit,
    remark: () -> Unit,
) {
    val identity = state.identityKey
    val accountScope = state.accountScope
    val sessionId = accountScope?.session?.id
    val friendshipId = contact.friendshipId
    val conversationId = checkNotNull(contact.conversationId)
    var pendingDeleteRaw by rememberSaveable(identity, sessionId, contact.id) {
        mutableStateOf<List<String>?>(null)
    }
    var requestId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    fun resolveDeleteTarget(
        current: AppState,
        intent: PendingContactDelete,
    ): Pair<AccountScope, HumanContact>? {
        val currentAccount = current.accountScope ?: return null
        if (!model.isCurrentAccount(currentAccount)) return null
        if (current.identityKey != intent.identityKey || currentAccount.session.id != intent.sessionId) return null
        val currentContact = current.chat.contacts.firstOrNull { it.id == intent.peerId } ?: return null
        if (currentContact.friendshipId != intent.friendshipId) return null
        return currentAccount to currentContact
    }
    val pendingDelete = PendingContactDelete.decode(pendingDeleteRaw)
    val activeDelete = pendingDelete?.takeIf { resolveDeleteTarget(state, it) != null }
    fun clearPendingDelete(intent: PendingContactDelete) {
        if (PendingContactDelete.decode(pendingDeleteRaw) == intent) {
            pendingDeleteRaw = null
        }
    }
    LaunchedEffect(pendingDelete, activeDelete) {
        if (pendingDelete != null && activeDelete == null) {
            clearPendingDelete(pendingDelete)
        }
    }
    Header(title = "好友资料", back = back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PersonRow(
            name = contact.displayName,
            avatar = contact.peer.avatar,
            detail = listOfNotNull(
                contact.peer.nickname.takeIf { it != contact.displayName },
                "账号：${contact.peer.username}",
            ).joinToString("\n"),
        )
        Spacer(Modifier.height(10.dp))
        SettingRow(
            title = if (contact.state == "active") "发消息" else "查看聊天记录",
            click = chat,
        )
        Spacer(Modifier.height(10.dp))
        SettingRow(title = "备注", value = contact.remark, click = remark)
        SwitchRow(
            label = "消息免打扰",
            checked = conversationId in state.alerts.muted,
            enabled = true,
            modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 18.dp),
            change = { model.setMuted(conversationId, it) },
        )
        if (contact.active || contact.stoppedByMe) SettingRow(
            title = if (contact.stoppedByMe) "取消停用" else "停用联系",
            click = if (state.isBusy(ActionTarget.Contact(contact.id))) null else ({
                val change = if (contact.stoppedByMe) ContactChange.Resume else ContactChange.Stop
                model.changeContact(origin, contact, change)
            }),
        )
        if (!contact.active && !contact.stopped) {
            val request = contact.requestId
            when {
                contact.incoming && request != null -> SettingRow(
                    title = "同意好友申请",
                    click = if (state.isBusy(ActionTarget.Contact(contact.id))) null else ({ model.acceptContact(origin, contact.id, request) }),
                )
                request != null -> SettingRow(title = "等待对方同意")
                else -> SettingRow(
                    title = "重新添加好友",
                    click = if (state.isBusy(ActionTarget.Contact(contact.id))) null else ({
                        model.requestContact(origin, contact.id, requestId) { requestId = UUID.randomUUID().toString() }
                    }),
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        TextButton(
            onClick = {
                val live = model.state.value
                val liveAccount = live.accountScope ?: return@TextButton
                if (
                    live.isBusy(ActionTarget.Contact(contact.id)) ||
                    liveAccount !== accountScope ||
                    !model.isCurrentAccount(liveAccount) ||
                    live.identityKey != identity
                ) return@TextButton
                val liveContact = live.chat.contacts.firstOrNull { it.id == contact.id } ?: return@TextButton
                val liveFriendshipId = liveContact.friendshipId ?: return@TextButton
                if (liveAccount.session.id == sessionId && liveFriendshipId == friendshipId) {
                    pendingDeleteRaw = PendingContactDelete(
                        intentId = UUID.randomUUID().toString(),
                        identityKey = live.identityKey,
                        sessionId = liveAccount.session.id,
                        peerId = liveContact.id,
                        friendshipId = liveFriendshipId,
                    ).encode()
                }
            },
            enabled = !state.isBusy(ActionTarget.Contact(contact.id)) && sessionId != null && friendshipId != null,
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).height(54.dp),
        ) { Text("删除好友", color = MaterialTheme.colorScheme.error) }
    }
    activeDelete?.let { intent ->
        AlertDialog(
            onDismissRequest = { clearPendingDelete(intent) },
            title = { Text("删除好友") },
            text = { Text("删除后，你的会话入口将隐藏。重新添加后可查看原聊天记录。") },
            confirmButton = {
                TextButton(
                    enabled = !state.isBusy(ActionTarget.Contact(contact.id)),
                    onClick = {
                        if (PendingContactDelete.decode(pendingDeleteRaw) != intent) return@TextButton
                        val live = model.state.value
                        val resolved = resolveDeleteTarget(live, intent)
                        if (resolved == null) {
                            clearPendingDelete(intent)
                            return@TextButton
                        }
                        val (liveAccount, liveContact) = resolved
                        val accepted = model.changeContact(
                            origin = origin,
                            contact = liveContact,
                            change = ContactChange.Delete,
                            account = liveAccount,
                        )
                        if (accepted || resolveDeleteTarget(model.state.value, intent) == null) {
                            clearPendingDelete(intent)
                        }
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { clearPendingDelete(intent) }) { Text("取消") } },
        )
    }
}

@Composable
internal fun ContactRemarkPage(initial: String, busy: Boolean, save: (String) -> Unit, back: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    Header(title = "备注", back = back)
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(24.dp).imePadding()) {
        Field(value = text, change = { text = it.take(64) }, label = "备注", enabled = !busy)
        Spacer(Modifier.height(20.dp))
        PrimaryButton(text = "保存", busy = busy, enabled = true, click = { save(text.trim()) })
    }
}

@Composable
internal fun PersonRow(
    name: String,
    avatar: String?,
    detail: String? = null,
    open: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
            .then(if (open == null) Modifier else Modifier.clickable(onClick = open))
            .heightIn(min = 62.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Avatar(size = 42, imageData = avatar)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
    HorizontalDivider(thickness = 0.5.dp, modifier = Modifier.padding(start = 72.dp))
}

@Composable
private fun PageStatus(text: String) {
    Text(
        text, modifier = Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}
