package local.aichat.feature.groups

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Add
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.delay
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.target
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.DestructiveAction
import local.aichat.data.AccountScope
import local.aichat.data.ContactAction
import local.aichat.data.GroupInfo
import local.aichat.data.SharedGroup
import local.aichat.data.SharedGroupMember
import local.aichat.data.SharedMemberAction
import local.aichat.data.availableAction
import local.aichat.feature.contacts.PersonRow
import local.aichat.ui.*

@Composable
internal fun GroupKindPage(back: () -> Unit, personal: () -> Unit, shared: () -> Unit) {
    Header(title = "发起群聊", back = back)
    Spacer(Modifier.height(10.dp))
    SettingRow(title = "个人群", click = personal)
    SettingRow(title = "共享群", click = shared)
}

private data class PendingSharedInvite(
    val identityKey: String,
    val sessionId: String,
    val groupId: String,
    val groupMembershipId: String,
    val actorMembershipId: String,
    val requestId: String,
    val submissionId: String,
    val selectionRevision: Int,
    val targetIds: List<String>,
) {
    fun encode(): ArrayList<String> = arrayListOf(
        identityKey,
        sessionId,
        groupId,
        groupMembershipId,
        actorMembershipId,
        requestId,
        submissionId,
        selectionRevision.toString(),
        *targetIds.toTypedArray(),
    )

    companion object {
        fun decode(values: List<String>?): PendingSharedInvite? {
            if (values == null || values.size < 9) return null
            val selectionRevision = values[7].toIntOrNull() ?: return null
            return PendingSharedInvite(
                identityKey = values[0],
                sessionId = values[1],
                groupId = values[2],
                groupMembershipId = values[3],
                actorMembershipId = values[4],
                requestId = values[5],
                submissionId = values[6],
                selectionRevision = selectionRevision,
                targetIds = values.drop(8),
            )
        }
    }
}

/** 创建时可暂不选好友，后续邀请沿用同一个选择页面。 */
@Composable
internal fun SelectSharedFriends(
    state: AppState,
    targetId: String,
    group: SharedGroup?,
    back: () -> Unit,
    source: GroupInfo? = null,
    settled: (() -> Unit)? = null,
    model: AppViewModel? = null,
    invite: ((SharedGroup, String, Set<String>, () -> Unit) -> Unit)? = null,
    save: (String, Set<String>, Set<String>) -> Unit = { _, _, _ -> },
) {
    val identity = state.identityKey
    val accountScope = state.accountScope
    val sessionId = accountScope?.session?.id
    val me = group?.members?.firstOrNull { it.id == state.profile?.id }
    var title by rememberSaveable { mutableStateOf(source?.title.orEmpty()) }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var selectedRoles by rememberSaveable {
        mutableStateOf(ArrayList(source?.members.orEmpty().filter { it.active }.map { it.roleId }))
    }
    var selectionRevision by rememberSaveable(identity, group?.id) { mutableIntStateOf(0) }
    var inviteBindingRaw by rememberSaveable(identity, group?.id) {
        mutableStateOf<List<String>?>(null)
    }
    val members = group?.members.orEmpty().mapTo(hashSetOf()) { it.id }
    val friends = state.chat.contacts.filter { it.active && it.visible && it.id !in members }
        .sortedBy { it.displayName }
    val valid = selected.filterTo(linkedSetOf()) { id -> friends.any { it.id == id } }
    val shown = friends.filter { it.matchesName(query.trim()) }
    val roles = if (group == null) state.chat.friends.filter { it.state != "revoked" } else emptyList()
    val validRoles = roles.filter { it.id in selectedRoles }.mapTo(linkedSetOf()) { it.id }
    val shownRoles = roles.filter { it.matchesName(query.trim()) }.sortedBy { it.displayName }

    val latestIdentity by rememberUpdatedState(identity)
    val latestAccountScope by rememberUpdatedState(accountScope)
    val latestGroup by rememberUpdatedState(group)
    val latestMe by rememberUpdatedState(me)
    val target = ActionTarget.Group(targetId)
    val busy = state.isBusy(target)
    val latestBusy by rememberUpdatedState(busy)
    val latestInvite by rememberUpdatedState(invite)
    val latestSettled by rememberUpdatedState(settled)

    fun clearInviteBinding(expected: PendingSharedInvite): Boolean {
        if (PendingSharedInvite.decode(inviteBindingRaw) != expected) return false
        inviteBindingRaw = null
        return true
    }

    fun liveGroupFor(binding: PendingSharedInvite): SharedGroup? {
        val vm = model ?: return null
        val current = vm.state.value
        val account = current.accountScope ?: return null
        if (!vm.isCurrentAccount(account) || current.identityKey != binding.identityKey ||
            account.session.id != binding.sessionId
        ) return null
        val liveGroup = current.chat.sharedGroups.firstOrNull { it.id == binding.groupId } ?: return null
        val liveMe = liveGroup.members.firstOrNull { it.id == account.session.accountId }
        return liveGroup.takeIf {
            it.active && it.membershipId == binding.groupMembershipId &&
                liveMe?.membershipId == binding.actorMembershipId
        }
    }

    val inviteBinding = PendingSharedInvite.decode(inviteBindingRaw)
    val matchedBinding = inviteBinding?.takeIf {
        it.identityKey == identity && it.sessionId == sessionId && group != null && it.groupId == group.id &&
            group.active && group.membershipId == it.groupMembershipId && me?.membershipId == it.actorMembershipId
    }
    val passiveSubset = matchedBinding != null && matchedBinding.selectionRevision == selectionRevision &&
        matchedBinding.targetIds != valid.sorted()
    LaunchedEffect(inviteBinding, matchedBinding, members, valid, busy) {
        val pending = inviteBinding ?: return@LaunchedEffect
        val liveGroup = liveGroupFor(pending)
        if (liveGroup == null) {
            clearInviteBinding(pending)
        } else if (model?.state?.value?.isBusy(target) == false &&
            pending.targetIds.all { target -> liveGroup.members.any { it.id == target } } &&
            clearInviteBinding(pending) && selectionRevision == pending.selectionRevision
        ) {
            latestSettled?.invoke()
        }
    }

    Header(
        title = if (group == null) "创建共享群" else "邀请好友",
        back = back,
        actions = {
            TextButton(
                enabled = !busy && if (group == null) {
                    title.isNotBlank()
                } else {
                    group.active && sessionId != null && me != null && valid.isNotEmpty() && !passiveSubset
                },
                onClick = {
                    if (group == null) {
                        save(title.trim(), valid, validRoles)
                    } else if (!latestBusy && model?.state?.value?.isBusy(target) == false) {
                        val currentGroup = latestGroup
                        val currentAccount = latestAccountScope
                        val currentSessionId = currentAccount?.session?.id
                        val currentMe = latestMe
                        if (
                            currentGroup != null &&
                            currentGroup.active &&
                            latestIdentity == identity &&
                            currentAccount != null &&
                            currentAccount === accountScope &&
                            model?.isCurrentAccount(currentAccount) == true &&
                            currentSessionId != null &&
                            currentSessionId == sessionId &&
                            currentGroup.id == group.id &&
                            currentGroup.membershipId == group.membershipId &&
                            currentMe != null &&
                            currentMe.membershipId == me?.membershipId
                        ) {
                            val live = model?.state?.value ?: return@TextButton
                            val currentMembers = live.chat.sharedGroups.firstOrNull { it.id == currentGroup.id }
                                ?.members?.mapTo(hashSetOf()) { it.id } ?: return@TextButton
                            val currentValid = selected.filterTo(linkedSetOf()) { id ->
                                live.chat.contacts.any { it.active && it.visible && it.id !in currentMembers && it.id == id }
                            }
                            val normalizedTargets = currentValid.sorted()
                            if (normalizedTargets.isNotEmpty()) {
                                val existing = PendingSharedInvite.decode(inviteBindingRaw)
                                    ?.takeIf { liveGroupFor(it) != null && it.groupId == currentGroup.id }
                                if (existing != null && existing.selectionRevision == selectionRevision &&
                                    existing.targetIds != normalizedTargets
                                ) return@TextButton
                                val requestId = existing?.takeIf { it.targetIds == normalizedTargets }?.requestId
                                    ?: UUID.randomUUID().toString()
                                val nextBinding = PendingSharedInvite(
                                    identityKey = identity,
                                    sessionId = currentSessionId,
                                    groupId = currentGroup.id,
                                    groupMembershipId = currentGroup.membershipId,
                                    actorMembershipId = currentMe.membershipId,
                                    requestId = requestId,
                                    submissionId = UUID.randomUUID().toString(),
                                    selectionRevision = selectionRevision,
                                    targetIds = normalizedTargets,
                                )
                                val confirmedGroup = liveGroupFor(nextBinding) ?: return@TextButton
                                inviteBindingRaw = nextBinding.encode()
                                latestInvite?.invoke(confirmedGroup, requestId, currentValid) completed@{
                                    if (liveGroupFor(nextBinding) == null || !clearInviteBinding(nextBinding)) {
                                        return@completed
                                    }
                                    if (selectionRevision == nextBinding.selectionRevision) latestSettled?.invoke()
                                }
                            }
                        }
                    }
                },
            ) {
                val action = if (group == null) "创建" else "邀请"
                val count = valid.size + validRoles.size
                Text(if (count == 0) action else "$action（$count）")
            }
        },
    )
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        if (passiveSubset) item {
            Text("好友名单已变化，请等待同步或重新勾选要邀请的好友。", Modifier.padding(16.dp))
        }
        if (group == null) item {
            Box(Modifier.padding(16.dp)) {
                Field(value = title, change = { title = it.take(64) }, label = "群聊名称", enabled = !busy)
            }
        }
        if (friends.size + roles.size >= 8 || query.isNotEmpty()) item {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Field(query, { query = it }, if (group == null) "搜索好友与角色" else "搜索好友", enabled = !busy)
            }
        }
        if (shown.isEmpty() && shownRoles.isEmpty()) item {
            Text(
                if (query.isBlank()) "暂无可邀请的好友" else "没有匹配的好友",
                Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (group == null && shown.isNotEmpty()) item { MemberSection("真人好友") }
        items(shown, key = { it.id }) { friend ->
            val checked = friend.id in selected
            val toggle = {
                if (group == null || (model?.state?.value?.isBusy(target) == false && !latestBusy)) {
                    val updated = ArrayList(if (friend.id in selected) selected - friend.id else (selected + friend.id).take(100))
                    if (updated != selected) {
                        selected = updated
                        selectionRevision++
                    }
                }
            }
            PersonRow(name = friend.displayName, avatar = friend.peer.avatar, open = toggle) {
                Checkbox(checked = checked, enabled = !busy, onCheckedChange = { toggle() })
            }
        }
        if (shownRoles.isNotEmpty()) item { MemberSection("AI 角色") }
        items(shownRoles, key = { it.id }) { role ->
            val checked = role.id in selectedRoles
            val toggle = {
                selectedRoles = ArrayList(if (checked) selectedRoles - role.id else (selectedRoles + role.id).take(100))
            }
            PersonRow(name = role.displayName, avatar = role.avatar, open = toggle) {
                Checkbox(checked = checked, enabled = !busy, onCheckedChange = { toggle() })
            }
        }
    }
}

private data class PendingSharedLeave(
    val intentId: String,
    val identityKey: String,
    val sessionId: String,
    val groupId: String,
    val groupMembershipId: String,
    val memberMembershipId: String,
) {
    fun encode(): ArrayList<String> = arrayListOf(
        intentId,
        identityKey,
        sessionId,
        groupId,
        groupMembershipId,
        memberMembershipId,
    )

    companion object {
        fun decode(values: List<String>?): PendingSharedLeave? =
            if (values != null && values.size == 6) {
                PendingSharedLeave(values[0], values[1], values[2], values[3], values[4], values[5])
            } else {
                null
            }
    }
}

@Composable
internal fun SharedGroupSettings(
    origin: ActionOrigin,
    state: AppState, group: SharedGroup, model: AppViewModel, back: () -> Unit,
    members: () -> Unit, profile: (SharedGroupMember) -> Unit,
    invite: () -> Unit, search: () -> Unit, edit: (String) -> Unit, roles: () -> Unit,
) {
    val identity = state.identityKey
    val accountScope = state.accountScope
    val target = ActionTarget.Group(group.id)
    val busy = state.isBusy(target)
    val me = group.members.firstOrNull { it.id == state.profile?.id }
    val owner = group.ownedBy(me?.id)
    val preview = remember(group, me) { group.orderedMembers(me?.id) }
    val identities = group.mentionOptions(state.chat, me?.id, displayRemarks = true).distinctIdentities()
    var pendingLeaveRaw by rememberSaveable(
        identity,
        accountScope?.session?.id,
        group.id,
        group.membershipId,
        me?.membershipId,
        owner,
        group.active,
    ) {
        mutableStateOf<List<String>?>(null)
    }
    fun resolveLeaveTarget(
        current: AppState,
        intent: PendingSharedLeave,
    ): Triple<AccountScope, SharedGroup, SharedGroupMember>? {
        val currentAccount = current.accountScope ?: return null
        if (!model.isCurrentAccount(currentAccount)) return null
        if (current.identityKey != intent.identityKey || currentAccount.session.id != intent.sessionId) return null
        val currentGroup = current.chat.sharedGroups.firstOrNull { it.id == intent.groupId } ?: return null
        if (!currentGroup.active || currentGroup.membershipId != intent.groupMembershipId) return null
        val currentMe = currentGroup.members.firstOrNull { it.id == current.profile?.id } ?: return null
        if (currentMe.membershipId != intent.memberMembershipId || currentGroup.ownedBy(currentMe.id)) return null
        return Triple(currentAccount, currentGroup, currentMe)
    }
    fun clearPendingLeave(intent: PendingSharedLeave) {
        if (PendingSharedLeave.decode(pendingLeaveRaw) == intent) pendingLeaveRaw = null
    }
    val pendingLeave = PendingSharedLeave.decode(pendingLeaveRaw)
    val activeLeave = pendingLeave?.takeIf { resolveLeaveTarget(state, it) != null }
    LaunchedEffect(pendingLeave, activeLeave) {
        if (pendingLeave != null && activeLeave == null) {
            clearPendingLeave(pendingLeave)
        }
    }
    Header(title = "群聊信息", back = back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SettingRow(title = "群成员", value = group.members.size.toString(), click = members)
        GroupMemberPreview {
            val visible = if (group.active) 4 else 5
            preview.take(visible).forEach { member ->
                key(member.id) {
                    MemberPreviewTile(
                        name = state.chat.displayName(member.id, member.displayName),
                        identity = identities[member.id]?.substringAfterLast(" · "),
                        open = { profile(member) },
                    ) {
                        Avatar(size = 40, imageData = sharedAvatarData(group.id, member.avatarId, state.connected, model))
                    }
                }
            }
            if (group.active) MemberPreviewTile(name = "邀请好友", open = invite) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Add, contentDescription = null)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        SettingRow(title = "群聊名称", value = group.title, click = if (owner && group.active) ({ edit("title") }) else null)
        if (group.active) {
            SettingRow(title = "我在本群的昵称", value = me?.nickname.orEmpty(), click = { edit("nickname") })
        }
        Spacer(Modifier.height(10.dp))
        SettingRow(title = "查找聊天记录", click = search)
        if (group.active) {
            Spacer(Modifier.height(10.dp))
            SwitchRow(
                label = "消息免打扰",
                checked = group.id in state.alerts.muted,
                enabled = true,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp),
                change = { model.setMuted(group.id, it) },
            )
            Spacer(Modifier.height(10.dp))
            SettingRow(title = "群内 AI", value = group.members.count { it.isRole }.toString(), click = roles)
            if (owner) SwitchRow(
                label = "群内 AI 自主交流",
                checked = group.allowAutonomy,
                enabled = !busy,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp),
                change = { model.editShared(origin = origin, group = group, field = "allow_autonomy", value = it) },
            )
        }
        if (group.active && me != null) {
            val entryIsOwner = owner
            Spacer(Modifier.height(10.dp))
            TextButton(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).height(54.dp),
                enabled = !busy,
                onClick = {
                    val live = model.state.value
                    val liveAccount = live.accountScope ?: return@TextButton
                    if (
                        live.isBusy(target) ||
                        liveAccount !== accountScope ||
                        !model.isCurrentAccount(liveAccount) ||
                        live.identityKey != identity
                    ) return@TextButton
                    val liveGroup = live.chat.sharedGroups.firstOrNull { it.id == group.id } ?: return@TextButton
                    val liveMe = liveGroup.members.firstOrNull { it.id == live.profile?.id } ?: return@TextButton
                    val liveOwner = liveGroup.ownedBy(liveMe.id)
                    if (
                        liveGroup.membershipId == group.membershipId &&
                        liveGroup.active &&
                        liveMe.membershipId == me.membershipId &&
                        liveOwner == entryIsOwner
                    ) {
                        if (liveOwner) {
                            model.requestSharedDissolution(account = liveAccount, origin = origin, group = liveGroup, member = liveMe)
                        } else {
                            pendingLeaveRaw = PendingSharedLeave(
                                intentId = UUID.randomUUID().toString(),
                                identityKey = live.identityKey,
                                sessionId = liveAccount.session.id,
                                groupId = liveGroup.id,
                                groupMembershipId = liveGroup.membershipId,
                                memberMembershipId = liveMe.membershipId,
                            ).encode()
                        }
                    }
                },
            ) { Text(if (owner) "解散群聊" else "退出群聊", color = MaterialTheme.colorScheme.error) }
        }
    }
    activeLeave?.let { intent ->
        AlertDialog(
            onDismissRequest = { clearPendingLeave(intent) },
            title = { Text("退出群聊") },
            text = { Text("退出后可查看此前的聊天记录。") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (PendingSharedLeave.decode(pendingLeaveRaw) != intent) return@TextButton
                        val live = model.state.value
                        val target = resolveLeaveTarget(live, intent)
                        if (target == null) {
                            clearPendingLeave(intent)
                            return@TextButton
                        }
                        val (liveAccount, liveGroup, liveMe) = target
                        val accepted = model.manageShared(
                            origin = origin,
                            group = liveGroup,
                            member = liveMe,
                            operation = SharedMemberAction.Leave,
                            account = liveAccount,
                        )
                        if (accepted || resolveLeaveTarget(model.state.value, intent) == null) {
                            clearPendingLeave(intent)
                        }
                    },
                ) { Text("退出", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { clearPendingLeave(intent) }) { Text("取消") } },
        )
    }
    PendingDestructiveDialog(
        state = state, model = model, origin = origin,
        action = DestructiveAction.DissolveSharedGroup, targetId = group.id,
        text = "解散后，成员仍可查看解散前的聊天记录。",
    )
}

@Composable
internal fun PendingDestructiveDialog(
    state: AppState,
    model: AppViewModel,
    origin: ActionOrigin,
    action: DestructiveAction,
    targetId: String,
    text: String,
    title: String = "解散群聊",
    confirmLabel: String = "确认解散",
) {
    val account = state.accountScope ?: return
    val entryKey = origin.entryKey
    val busy = state.isBusy(action.target(targetId))
    val pending = state.pendingConfirmations[entryKey]?.takeIf {
        it.sessionId == account.session.id && it.action == action && it.targetId == targetId &&
            model.isConfirmationProjectionValid(state.chat, state.profile, it)
    } ?: return
    val token = pending.token ?: return
    val deadline = pending.readyAtElapsedMs ?: return
    fun secondsLeft(): Long {
        val ms = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        return ms / 1000 + if (ms % 1000 == 0L) 0 else 1
    }
    var remaining by remember(pending.intentId, deadline) { mutableLongStateOf(secondsLeft()) }
    LaunchedEffect(pending.intentId, deadline) {
        while (true) {
            remaining = secondsLeft()
            if (remaining == 0L) break
            delay((deadline - SystemClock.elapsedRealtime()).coerceIn(1L, 1000L))
        }
    }
    val dismiss = { model.dismissPendingConfirmation(account, entryKey, pending.intentId, token) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(enabled = remaining == 0L && !busy, onClick = {
                model.confirmPendingAction(account = account, origin = origin, intentId = pending.intentId, token = token)
            }) {
                Text(
                    if (remaining > 0) "$confirmLabel（$remaining 秒）" else confirmLabel,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

private data class PendingSharedMemberAction(
    val intentId: String,
    val account: AccountScope,
    val groupId: String,
    val groupMembershipId: String,
    val membershipId: String,
    val action: SharedMemberAction,
)

@Composable
internal fun SharedRosterPage(
    state: AppState, group: SharedGroup, model: AppViewModel, origin: ActionOrigin, back: () -> Unit,
    profile: (SharedGroupMember) -> Unit,
) {
    val target = ActionTarget.Group(group.id)
    val busy = state.isBusy(target)
    val owner = group.ownedBy(state.profile?.id)
    var selected by rememberSaveable(state.identityKey, group.id, group.membershipId, owner) {
        mutableStateOf<String?>(null)
    }
    var query by rememberSaveable { mutableStateOf("") }
    val selectedMember = if (owner) {
        group.members.firstOrNull {
            it.membershipId == selected && it.id != group.ownerId && !it.isRole
        }
    } else {
        null
    }
    var pendingAction by remember(state.accountScope, group.id, group.membershipId, owner, selectedMember?.membershipId) {
        mutableStateOf<PendingSharedMemberAction?>(null)
    }
    fun resolveMemberActionTarget(
        current: AppState,
        operation: PendingSharedMemberAction,
    ): Pair<SharedGroup, SharedGroupMember>? {
        if (current.accountScope !== operation.account || !model.isCurrentAccount(operation.account)) return null
        val currentGroup = current.chat.sharedGroups.firstOrNull { it.id == operation.groupId } ?: return null
        if (!currentGroup.active || currentGroup.membershipId != operation.groupMembershipId) return null
        if (!currentGroup.ownedBy(current.profile?.id)) return null
        val currentTarget = currentGroup.members.firstOrNull {
            it.membershipId == operation.membershipId && it.id != currentGroup.ownerId && !it.isRole
        } ?: return null
        return currentGroup to currentTarget
    }
    fun clearPendingAction(operation: PendingSharedMemberAction) {
        if (pendingAction?.intentId == operation.intentId) {
            selected = null
            pendingAction = null
        }
    }
    LaunchedEffect(selectedMember?.membershipId) {
        if (selectedMember == null && selected != null) {
            selected = null
        }
    }
    LaunchedEffect(pendingAction, state) {
        val current = pendingAction
        if (current != null && resolveMemberActionTarget(state, current) == null) {
            clearPendingAction(current)
        }
    }
    val identities = group.mentionOptions(state.chat, state.profile?.id, displayRemarks = true).distinctIdentities()
    Header(title = "群成员（${group.members.size}）", back = back)
    val term = query.trim()
    val shown = remember(group.members, group.ownerId, state.profile?.id, state.chat.contacts, state.chat.friends, term) {
        group.members.filter { member ->
            val remark = state.chat.displayName(member.id, member.displayName)
            listOf(member.displayName, member.person.nickname, member.person.username, remark)
                .any { it.contains(term, ignoreCase = true) }
        }.sortedWith(
            compareBy(
                { it.id != group.ownerId },
                { it.id != state.profile?.id },
                { state.chat.displayName(it.id, it.displayName) },
                { it.id },
            )
        )
    }
    LazyColumn(Modifier.imePadding()) {
        if (group.members.size >= 8 || query.isNotEmpty()) item {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                CompactSearch(query, { query = it }, "搜索群成员")
            }
        }
        if (shown.isEmpty()) item {
            Text("没有匹配的群成员", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(shown, key = { it.id }) { member ->
            val name = state.chat.displayName(member.id, member.displayName)
            val manageable = owner && member.id != group.ownerId && !member.isRole
            PersonRow(
                name = name, avatar = sharedAvatarData(group.id, member.avatarId, state.connected, model),
                 detail = listOfNotNull(
                     if (member.isRole) "AI 角色" else "群主".takeIf { member.id == group.ownerId },
                     identities[member.id],
                 ).joinToString(" · ").ifBlank { null },
                open = { profile(member) },
            ) {
                if (manageable) IconButton(
                    onClick = {
                        selected = member.membershipId
                        pendingAction = null
                    },
                ) {
                    Icon(Icons.Outlined.MoreHoriz, contentDescription = "管理$name")
                }
            }
        }
    }
    if (owner && selectedMember != null) {
        val target = selectedMember
        val dismiss = {
            selected = null
            pendingAction = null
        }
        val operation = pendingAction?.takeIf {
            resolveMemberActionTarget(state, it) != null && it.membershipId == target.membershipId
        }
        fun startMemberAction(action: SharedMemberAction) {
            val pageAccount = state.accountScope ?: return
            val live = model.state.value
            val account = live.accountScope ?: return
            if (account !== pageAccount || !model.isCurrentAccount(account)) return
            val liveGroup = live.chat.sharedGroups.firstOrNull { it.id == group.id } ?: return
            if (!liveGroup.active || liveGroup.membershipId != group.membershipId) return
            if (!liveGroup.ownedBy(live.profile?.id)) return
            val liveTarget = liveGroup.members.firstOrNull {
                it.membershipId == target.membershipId && it.id != liveGroup.ownerId && !it.isRole
            } ?: return
            pendingAction = PendingSharedMemberAction(
                intentId = UUID.randomUUID().toString(),
                account = account,
                groupId = liveGroup.id,
                groupMembershipId = liveGroup.membershipId,
                membershipId = liveTarget.membershipId,
                action = action,
            )
        }
        if (operation == null) {
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(state.chat.displayName(target.id, target.displayName)) },
                text = {
                    Column {
                        SettingRow(
                            title = "转让群主",
                            click = { startMemberAction(SharedMemberAction.Transfer) },
                        )
                        SettingRow(
                            title = "移出群聊",
                            click = { startMemberAction(SharedMemberAction.Remove) },
                        )
                    }
                },
                confirmButton = { TextButton(onClick = dismiss) { Text("取消") } },
            )
        } else {
            val name = state.chat.displayName(target.id, target.displayName)
            val identity = target.person.username
            val caption = if (operation.action == SharedMemberAction.Transfer) "转让群主" else "移出群聊"
            AlertDialog(
                onDismissRequest = { clearPendingAction(operation) },
                title = { Text(caption) },
                text = {
                    Column {
                        Text(
                            if (operation.action == SharedMemberAction.Transfer) "将群主转让给$name？"
                            else "将${name}移出群聊？"
                        )
                        if (identity.isNotBlank()) Text(identity, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (pendingAction?.intentId != operation.intentId) return@TextButton
                            val live = model.state.value
                            val resolved = resolveMemberActionTarget(live, operation)
                            if (resolved == null) {
                                clearPendingAction(operation)
                                return@TextButton
                            }
                            val (liveGroup, liveTarget) = resolved
                            val accepted = model.manageShared(
                            origin = origin,
                                group = liveGroup,
                                member = liveTarget,
                                operation = operation.action,
                                account = operation.account,
                            )
                            if (accepted || resolveMemberActionTarget(model.state.value, operation) == null) {
                                clearPendingAction(operation)
                            }
                        },
                        enabled = !busy,
                    ) { Text("确认") }
                },
                dismissButton = { TextButton(onClick = { clearPendingAction(operation) }) { Text("取消") } },
            )
        }
    }
}

@Composable
internal fun SharedPersonPage(
    state: AppState, group: SharedGroup, memberId: String, name: String, role: Boolean,
    model: AppViewModel, origin: ActionOrigin, back: () -> Unit, add: (String) -> Unit, openContact: () -> Unit,
) {
    val member = group.members.firstOrNull { it.id == memberId }
    val contact = state.chat.contacts.firstOrNull { it.id == memberId }
    val label = if (member?.isRole ?: role) "AI 角色" else "群成员"
    val identity = group.mentionOptions(state.chat, state.profile?.id, displayRemarks = true)
        .distinctIdentities()[memberId]
    Header(title = "成员资料", back = back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(size = 64, imageData = sharedAvatarData(group.id, member?.avatarId, state.connected, model))
            Spacer(Modifier.width(16.dp))
            Column {
                Text(state.chat.displayName(memberId, member?.displayName ?: name), style = MaterialTheme.typography.titleLarge)
                 Text(listOfNotNull(label, identity).joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
        SettingRow(title = "群聊", value = group.title)
        member?.person?.username?.takeIf(String::isNotBlank)?.let {
            SettingRow(title = "账号", value = it)
            if (group.active && member.id != state.profile?.id) {
                when (contact.availableAction()) {
                    ContactAction.Add -> SettingRow(title = "添加好友", click = { add(it) })
                    ContactAction.Accept -> SettingRow(
                        title = "同意好友申请",
                        click = if (state.isBusy(ActionTarget.Contact(memberId))) null else ({
                            model.acceptContact(
                                origin = origin,
                                peerId = memberId,
                                requestId = checkNotNull(contact?.requestId),
                                saved = openContact,
                            )
                        }),
                    )
                    ContactAction.Pending -> SettingRow(title = "好友申请", value = "等待同意")
                    ContactAction.Stopped -> SettingRow(title = "好友关系", value = "已停用")
                    ContactAction.Open -> SettingRow(title = "好友资料", click = openContact)
                }
            }
        }
        if (member != null && member.displayName != member.person.nickname) {
            SettingRow(title = "昵称", value = member.person.nickname)
        }
    }
}

@Composable
internal fun SharedGroupEdit(
    field: String, initial: String, busy: Boolean, back: () -> Unit, save: (String) -> Unit,
) {
    val name = field == "title"
    val label = if (name) "群聊名称" else "我在本群的昵称"
    var value by rememberSaveable { mutableStateOf(initial) }
    Header(title = label, back = back)
    Column(Modifier.padding(20.dp).imePadding()) {
        Field(value = value, change = { value = it.take(64) }, label = label, enabled = !busy)
        Spacer(Modifier.height(16.dp))
        PrimaryButton(text = "保存", busy = busy, enabled = !name || value.isNotBlank(), click = { save(value.trim()) })
    }
}
