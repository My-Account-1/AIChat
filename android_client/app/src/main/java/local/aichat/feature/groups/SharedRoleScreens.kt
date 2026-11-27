package local.aichat.feature.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.SharedGroup
import local.aichat.data.SharedGroupMember
import local.aichat.feature.contacts.PersonRow
import local.aichat.ui.*

@Composable
internal fun MemberSection(title: String) {
    Text(
        title,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelLarge,
    )
}

@Composable
internal fun SharedRolesPage(
    state: AppState, group: SharedGroup, model: AppViewModel,
    back: () -> Unit, add: () -> Unit, open: (String) -> Unit,
) {
    val people = group.members.associateBy { it.id }
    val roles = group.members.filter { it.isRole }.sortedBy { it.displayName }
    val identities = group.mentionOptions(state.chat, state.profile?.id, displayRemarks = true).distinctIdentities()
    Header(title = "群内 AI", back = back)
    LazyColumn(Modifier.fillMaxSize()) {
        item { SettingRow(title = "添加 AI 角色", click = add) }
        if (roles.isEmpty()) item { MemberSection("暂无 AI 角色") }
        items(roles, key = { it.id }) { member ->
            val canManage = group.canManageRole(state.profile?.id, member.id)
            PersonRow(
                name = state.chat.displayName(member.id, member.displayName),
                avatar = sharedAvatarData(group.id, member.avatarId, state.connected, model),
                detail = (identities[member.id] ?: people[member.creatorId]?.displayName),
                open = if (canManage) ({ open(member.id) }) else null,
            ) {
                if (canManage) Icon(
                    Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun SelectSharedRoles(
    state: AppState, group: SharedGroup, back: () -> Unit, save: (Set<String>) -> Unit,
) {
    val busy = state.isBusy(ActionTarget.Group(group.id))
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable(group.membershipId) { mutableStateOf(arrayListOf<String>()) }
    val members = group.members.mapTo(hashSetOf()) { it.id }
    val roles = state.chat.friends.filter { it.state != "revoked" && it.id !in members }
        .sortedBy { it.displayName }
    val selectedIds = roles.filter { it.id in selected }.mapTo(linkedSetOf()) { it.id }
    val shown = roles.filter { it.matchesName(query.trim()) }
    Header(title = "添加 AI 角色", back = back) {
        TextButton(
            enabled = !busy && selectedIds.isNotEmpty() && selectedIds.size <= group.remainingRoles,
            onClick = { save(selectedIds) },
        ) { Text(if (selectedIds.isEmpty()) "添加" else "添加（${selectedIds.size}）") }
    }
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        if (roles.size >= 8 || query.isNotEmpty()) item {
            Box(Modifier.padding(16.dp)) {
                Field(query, { query = it }, "搜索角色", enabled = !busy)
            }
        }
        if (roles.size > group.remainingRoles) item {
            MemberSection("还可添加 ${group.remainingRoles} 位")
        }
        if (shown.isEmpty()) item {
            MemberSection(if (query.isBlank()) "暂无可添加的角色" else "没有匹配的角色")
        }
        items(shown, key = { it.id }) { role ->
            val checked = role.id in selectedIds
            val toggle = {
                if (checked) selected = ArrayList(selected - role.id)
                else if (selectedIds.size < group.remainingRoles) selected = ArrayList(selected + role.id)
            }
            val enabled = !busy && (checked || selectedIds.size < group.remainingRoles)
            PersonRow(name = role.displayName, avatar = role.avatar, open = toggle.takeIf { enabled }) {
                Checkbox(checked = checked, enabled = enabled, onCheckedChange = { toggle() })
            }
        }
    }
}

@Composable
internal fun SharedRolePage(
    state: AppState, group: SharedGroup, member: SharedGroupMember, model: AppViewModel,
    origin: ActionOrigin, back: () -> Unit,
) {
    val busy = state.isBusy(ActionTarget.Group(group.id))
    val settings = group.roleSettings[member.id]
    var confirm by remember(member.membershipId, group.membershipId) { mutableStateOf(false) }
    var editNickname by remember(member.membershipId, group.membershipId) { mutableStateOf(false) }
    var nickname by remember(member.membershipId, group.membershipId) { mutableStateOf(member.nickname) }
    val display = state.chat.displayName(member.id, member.displayName)
    val identity = group.mentionOptions(state.chat, state.profile?.id, displayRemarks = true)
        .distinctIdentities()[member.id]
    Header(title = "群内角色设置", back = back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PersonRow(name = display, avatar = sharedAvatarData(group.id, member.avatarId, state.connected, model), detail = identity)
        if (settings != null) {
            Spacer(Modifier.height(10.dp))
            SettingRow(title = "群昵称", value = member.nickname, click = {
                nickname = member.nickname
                editNickname = true
            })
            RoleSwitch("允许他人直接触发回复", settings.direct, !busy) {
                model.editSharedRole(origin, group, member, "allow_direct", it)
            }
            RoleSwitch("允许自主发言", settings.autonomy, !busy) {
                model.editSharedRole(origin, group, member, "allow_autonomy", it)
            }
            RoleSwitch("在本群使用个人会话记忆", settings.personalMemory, !busy) {
                model.editSharedRole(origin, group, member, "allow_personal_memory", it)
            }
        }
        Spacer(Modifier.height(10.dp))
        TextButton(
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).height(54.dp),
            enabled = !busy,
            onClick = { confirm = true },
        ) { Text("移出群聊", color = MaterialTheme.colorScheme.error) }
    }
    if (editNickname) AlertDialog(
        onDismissRequest = { editNickname = false },
        title = { Text("群昵称") },
        text = { Field(nickname, { nickname = it.take(64) }, "群昵称", enabled = !busy) },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    if (model.state.value.isBusy(ActionTarget.Group(group.id))) return@TextButton
                    editNickname = false
                    model.editSharedRole(origin, group, member, "nickname", nickname.trim())
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = { editNickname = false }) { Text("取消") } },
    )
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("移出群聊") },
        text = { Text("将${display}移出群聊？") },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    if (model.state.value.isBusy(ActionTarget.Group(group.id))) return@TextButton
                    confirm = false
                    model.editSharedRole(origin, group, member, "remove", true)
                },
            ) { Text("移出", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}

@Composable
private fun RoleSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    SwitchRow(
        label = label,
        checked = checked,
        enabled = enabled,
        modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp),
        change = change,
    )
}
