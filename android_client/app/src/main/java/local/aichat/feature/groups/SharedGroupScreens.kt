package local.aichat.feature.groups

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
import kotlin.math.ceil
import kotlinx.coroutines.delay
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ContactAction
import local.aichat.data.GroupInfo
import local.aichat.data.SharedGroup
import local.aichat.data.SharedGroupMember
import local.aichat.data.SharedMemberAction
import local.aichat.data.availableAction
import local.aichat.feature.contacts.PersonRow
import local.aichat.ui.*
import org.json.JSONObject

@Composable
internal fun GroupKindPage(back: () -> Unit, personal: () -> Unit, shared: () -> Unit) {
    Header(title = "发起群聊", back = back)
    Spacer(Modifier.height(10.dp))
    SettingRow(title = "个人群", click = personal)
    SettingRow(title = "共享群", click = shared)
}

/** 创建时可暂不选好友，后续邀请沿用同一个选择页面。 */
@Composable
internal fun SelectSharedFriends(
    state: AppState, group: SharedGroup?, back: () -> Unit, source: GroupInfo? = null,
    save: (String, Set<String>, Set<String>) -> Unit,
) {
    var title by rememberSaveable { mutableStateOf(source?.title.orEmpty()) }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var selectedRoles by rememberSaveable {
        mutableStateOf(ArrayList(source?.members.orEmpty().filter { it.active }.map { it.roleId }))
    }
    val members = group?.members.orEmpty().mapTo(hashSetOf()) { it.id }
    val friends = state.chat.contacts.filter { it.active && it.visible && it.id !in members }
        .sortedBy { it.displayName }
    val valid = selected.filterTo(linkedSetOf()) { id -> friends.any { it.id == id } }
    val shown = friends.filter { it.matchesName(query.trim()) }
    val roles = if (group == null) state.chat.friends.filter { it.state != "revoked" } else emptyList()
    val validRoles = roles.filter { it.id in selectedRoles }.mapTo(linkedSetOf()) { it.id }
    val shownRoles = roles.filter { it.matchesName(query.trim()) }.sortedBy { it.displayName }
    Header(
        title = if (group == null) "创建共享群" else "邀请好友",
        back = back,
        actions = {
            TextButton(
                enabled = !state.busy && if (group == null) title.isNotBlank() else valid.isNotEmpty(),
                onClick = { save(title.trim(), valid, validRoles) },
            ) {
                val action = if (group == null) "创建" else "邀请"
                val count = valid.size + validRoles.size
                Text(if (count == 0) action else "$action（$count）")
            }
        },
    )
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        if (group == null) item {
            Box(Modifier.padding(16.dp)) {
                Field(value = title, change = { title = it.take(64) }, label = "群聊名称", enabled = !state.busy)
            }
        }
        if (friends.size + roles.size >= 8) item {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Field(query, { query = it }, if (group == null) "搜索好友与角色" else "搜索好友", enabled = !state.busy)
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
                selected = ArrayList(if (checked) selected - friend.id else (selected + friend.id).take(100))
            }
            PersonRow(name = friend.displayName, avatar = friend.peer.avatar, open = toggle) {
                Checkbox(checked = checked, enabled = !state.busy, onCheckedChange = { toggle() })
            }
        }
        if (shownRoles.isNotEmpty()) item { MemberSection("AI 角色") }
        items(shownRoles, key = { it.id }) { role ->
            val checked = role.id in selectedRoles
            val toggle = {
                selectedRoles = ArrayList(if (checked) selectedRoles - role.id else (selectedRoles + role.id).take(100))
            }
            PersonRow(name = role.displayName, avatar = role.avatar, open = toggle) {
                Checkbox(checked = checked, enabled = !state.busy, onCheckedChange = { toggle() })
            }
        }
    }
}

@Composable
internal fun SharedGroupSettings(
    state: AppState, group: SharedGroup, model: AppViewModel, back: () -> Unit,
    members: () -> Unit, profile: (SharedGroupMember) -> Unit,
    invite: () -> Unit, search: () -> Unit, edit: (String) -> Unit, roles: () -> Unit,
) {
    val me = group.members.firstOrNull { it.id == state.profile?.id }
    val owner = group.ownedBy(me?.id)
    val preview = remember(group, me) { group.orderedMembers(me?.id) }
    val identities = group.mentionOptions(state.chat, me?.id, displayRemarks = true).distinctIdentities()
    var leaving by rememberSaveable { mutableStateOf(false) }
    var confirmation by remember(group.membershipId, owner, group.active) { mutableStateOf<JSONObject?>(null) }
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
                enabled = !state.busy,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp),
                change = { model.editShared(group, "allow_autonomy", it) },
            )
        }
        if (group.active && me != null) {
            Spacer(Modifier.height(10.dp))
            TextButton(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).height(54.dp),
                enabled = !state.busy,
                onClick = {
                    if (owner) model.requestSharedDissolution(group.id) { confirmation = it }
                    else leaving = true
                },
            ) { Text(if (owner) "解散群聊" else "退出群聊", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (leaving && group.active && me != null) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("退出群聊") },
            text = { Text("退出后可查看此前的聊天记录。") },
            confirmButton = {
                TextButton(onClick = {
                    leaving = false
                    model.manageShared(group, me, SharedMemberAction.Leave)
                }) { Text("退出", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { leaving = false }) { Text("取消") } },
        )
    }
    confirmation?.let { value ->
        val token = value.getString("confirmation_id")
        TimedGroupDissolution(
            token = token,
            seconds = value.getDouble("wait_seconds"),
            text = "解散后，成员仍可查看解散前的聊天记录。",
            busy = state.busy,
            dismiss = { confirmation = null },
            confirm = { model.dissolveShared(group.id, token) },
        )
    }
}

@Composable
internal fun TimedGroupDissolution(
    token: String, seconds: Double, text: String, busy: Boolean, dismiss: () -> Unit, confirm: () -> Unit,
) {
    var remaining by remember(token) { mutableIntStateOf(ceil(seconds).toInt()) }
    LaunchedEffect(token) {
        while (remaining > 0) {
            delay(1000)
            remaining--
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("解散群聊") },
        text = { Text(text) },
        confirmButton = {
            TextButton(enabled = remaining == 0 && !busy, onClick = {
                dismiss()
                confirm()
            }) { Text(if (remaining > 0) "确认解散（${remaining} 秒）" else "确认解散") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
internal fun SharedRosterPage(
    state: AppState, group: SharedGroup, model: AppViewModel, back: () -> Unit,
    profile: (SharedGroupMember) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var action by remember { mutableStateOf<SharedMemberAction?>(null) }
    val owner = group.ownedBy(state.profile?.id)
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
                if (manageable) IconButton(onClick = { selected = member.membershipId }) {
                    Icon(Icons.Outlined.MoreHoriz, contentDescription = "管理$name")
                }
            }
        }
    }
    val member = group.members.firstOrNull { it.membershipId == selected }
    if (owner && member != null) {
        val dismiss = {
            selected = null
            action = null
        }
        val operation = action
        if (operation == null) {
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(state.chat.displayName(member.id, member.displayName)) },
                text = {
                    Column {
                        SettingRow(title = "转让群主", click = { action = SharedMemberAction.Transfer })
                        SettingRow(title = "移出群聊", click = { action = SharedMemberAction.Remove })
                    }
                },
                confirmButton = { TextButton(onClick = dismiss) { Text("取消") } },
            )
        } else {
            val name = state.chat.displayName(member.id, member.displayName)
            val identity = member.person.username
            val caption = if (operation == SharedMemberAction.Transfer) "转让群主" else "移出群聊"
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(caption) },
                text = {
                    Column {
                        Text(if (operation == SharedMemberAction.Transfer) "将群主转让给$name？"
                        else "将${name}移出群聊？")
                        if (identity.isNotBlank()) Text(identity, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        dismiss()
                        model.manageShared(group, member, operation)
                    }, enabled = !state.busy) { Text("确认") }
                },
                dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
            )
        }
    }
}

@Composable
internal fun SharedPersonPage(
    state: AppState, group: SharedGroup, memberId: String, name: String, role: Boolean,
    model: AppViewModel, back: () -> Unit, add: (String) -> Unit, openContact: () -> Unit,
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
                    ContactAction.Accept -> SettingRow(title = "同意好友申请", click = {
                        model.acceptContact(checkNotNull(contact?.requestId), saved = openContact)
                    })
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
