package local.aichat.feature.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ChatSummary
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.Profile
import local.aichat.data.SharedGroup
import local.aichat.ui.*
import org.json.JSONObject

@Composable
internal fun SelectGroupMembers(
    state: AppState,
    group: GroupInfo?,
    back: () -> Unit,
    rename: ((String, String) -> Unit)? = null,
    save: (String, Set<String>) -> Unit,
) {
    var title by rememberSaveable(group?.id) { mutableStateOf(group?.title.orEmpty()) }
    var memberSearch by rememberSaveable(group?.id) { mutableStateOf("") }
    var nicknameRole by remember(group?.id) { mutableStateOf<Friend?>(null) }
    var selected by
        rememberSaveable(group?.id) {
            mutableStateOf<List<String>>(
                ArrayList(group?.members.orEmpty().filter { it.active }.map { it.roleId })
            )
        }
    val term = memberSearch.trim()
    val candidates = remember(state.chat.friends) {
        state.chat.friends.filter { it.state != "revoked" }.sortedBy(Friend::displayName)
    }
    val identities = remember(candidates, group) {
        candidates.map { friend ->
            MentionOption(
                id = friend.id,
                name = group?.displayName(friend) ?: friend.displayName,
                avatar = friend.avatar,
                aliases = emptyList(),
                identity = friend.nickname,
            )
        }.distinctIdentities()
    }
    val friends = remember(candidates, group, term) {
        candidates.filter { it.matchesName(term, group?.groupName(it).orEmpty()) }
    }
    Header(title = if (group == null) "发起群聊" else "管理角色", back = back)
    Column(Modifier.fillMaxSize().imePadding()) {
        if (group == null) {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(16.dp)) {
                Field(title, { title = it.take(64) }, "群聊名称", enabled = !state.busy)
            }
        }
        Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp)) {
            Field(memberSearch, { memberSearch = it }, "搜索好友", enabled = !state.busy)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
            if (friends.isEmpty()) item {
                Text(if (term.isBlank()) "还没有可选好友" else "没有匹配的好友", modifier = Modifier.padding(20.dp))
            }
            items(friends, key = { it.id }) { friend ->
                val checked = friend.id in selected
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .toggleable(value = checked, enabled = !state.busy, role = Role.Checkbox) {
                            value ->
                            selected =
                                ArrayList(if (value) selected + friend.id else selected - friend.id)
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked, onCheckedChange = null, modifier = Modifier.padding(8.dp))
                    Avatar(size = 38, imageData = friend.avatar)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(group?.displayName(friend) ?: friend.displayName, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        identities[friend.id]?.let {
                            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (rename != null && group?.members?.any { it.roleId == friend.id && it.active } == true) {
                        TextButton(onClick = { nicknameRole = friend }, enabled = !state.busy) {
                            Text("群昵称")
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(start = 86.dp), thickness = .5.dp)
            }
        }
        Box(Modifier.padding(16.dp)) {
            PrimaryButton(
                text = if (group == null) "创建群聊（${selected.size}）" else "保存成员（${selected.size}）",
                busy = state.busy,
                enabled = group != null || (title.isNotBlank() && selected.isNotEmpty()),
                click = { save(title.trim(), selected.toSet()) },
            )
        }
    }
    nicknameRole?.let { role ->
        val member = group?.members?.firstOrNull { it.roleId == role.id && it.active }
        if (member != null) EditGroupDialog(
            field = EditGroupValue("群昵称", member.nickname) { rename?.invoke(role.id, it) },
            dismiss = { nicknameRole = null },
            busy = state.busy,
        )
    }
}

private data class EditGroupValue(
    val title: String,
    val value: String,
    val optional: Boolean = true,
    val save: (String) -> Unit,
)

@Composable
internal fun GroupSettings(
    state: AppState,
    group: GroupInfo,
    model: AppViewModel,
    back: () -> Unit,
    manage: () -> Unit,
    profile: (String) -> Unit,
    selfProfile: () -> Unit,
    search: () -> Unit,
    copyToShared: () -> Unit,
) {
    var edit by remember { mutableStateOf<EditGroupValue?>(null) }
    var confirmation by remember { mutableStateOf<JSONObject?>(null) }
    val roster = group.mentionOptions(state.chat, displayRemarks = true)
    val identities = roster.distinctIdentities()
    Header(title = "群聊信息", back = back)
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        item {
            SettingRow("群成员", value = (roster.size + if (state.profile == null) 0 else 1).toString())
            GroupMemberPreview {
                state.profile?.let { account ->
                    MemberPreviewTile(name = group.userNickname.ifBlank { account.nickname }, open = selfProfile) {
                        Avatar(profile = account, size = 40)
                    }
                }
                roster.take(4).forEach { member ->
                    MemberPreviewTile(
                        name = member.name,
                        identity = identities[member.id]?.substringAfterLast(" · "),
                        open = { profile(member.id) },
                    ) { Avatar(size = 40, imageData = member.avatar) }
                }
            }
            SettingRow("管理角色", click = manage)
        }
        item {
            Spacer(Modifier.height(12.dp))
            SettingRow(
                "群聊名称",
                value = group.title,
                click = {
                    edit =
                        EditGroupValue("群聊名称", group.title, optional = false) {
                            model.groupField(group.id, "title", it)
                        }
                },
            )
            SettingRow(
                "我在本群的昵称",
                value = group.userNickname,
                click = {
                    edit =
                        EditGroupValue("我在本群的昵称", group.userNickname) {
                            model.groupField(group.id, "user_nickname", it)
                        }
                },
            )
            HorizontalDivider(thickness = .5.dp)
            Spacer(Modifier.height(10.dp))
            SettingRow("查找聊天记录", click = search)
            SwitchRow(
                "消息免打扰",
                checked = group.id in state.alerts.muted,
                enabled = true,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
            ) { model.setMuted(group.id, it) }
            Spacer(Modifier.height(10.dp))
            SettingRow("创建共享群", click = copyToShared)
            SwitchRow(
                "允许 AI 自主交流",
                checked = group.allowAutonomy,
                enabled = !state.busy,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
            ) { model.groupAutonomy(group.id, enabled = it) }
        }
        item {
            Spacer(Modifier.height(12.dp))
            SettingRow(
                if (group.state == "inactive") "取消停用" else "停用群聊",
                click = { model.groupActive(group.id, active = group.state == "inactive") },
            )
            Spacer(Modifier.height(12.dp))
            TextButton(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).height(56.dp),
                enabled = !state.busy,
                onClick = {
                    model.requestDissolution(group.id) { confirmation = it }
                },
            ) {
                Text("解散群聊", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    edit?.let { field ->
        EditGroupDialog(field, dismiss = { edit = null }, busy = state.busy)
    }
    confirmation?.let { token ->
        val id = token.getString("confirmation_id")
        TimedGroupDissolution(
            token = id,
            seconds = token.getDouble("wait_seconds"),
            text = "解散后会从消息列表移除该群。",
            busy = state.busy,
            dismiss = { confirmation = null },
            confirm = { model.dissolveGroup(group.id, id) },
        )
    }
}

@Composable
private fun EditGroupDialog(field: EditGroupValue, dismiss: () -> Unit, busy: Boolean) {
    var value by remember(field) { mutableStateOf(field.value) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(field.title) },
        text = { Field(value, { value = it.take(64) }, field.title, enabled = !busy) },
        confirmButton = {
            TextButton(enabled = !busy && (field.optional || value.isNotBlank()), onClick = {
                dismiss()
                field.save(value.trim())
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
internal fun GroupDirectory(
    groups: List<GroupInfo>,
    friends: Map<String, Friend>,
    account: Profile?,
    shared: List<SharedGroup>,
    conversations: List<ChatSummary>,
    model: AppViewModel,
    connected: Boolean,
    common: Boolean,
    back: () -> Unit,
    open: (String) -> Unit,
    openShared: (String) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val term = search.trim()
    val sharedById = remember(shared) { shared.associateBy(SharedGroup::id) }
    val personalById = remember(groups) { groups.associateBy(GroupInfo::id) }
    val results = remember(sharedById, personalById, term, conversations) {
        val lastAt = conversations.associate { it.id to it.lastAt }
        val names = (sharedById.mapValues { it.value.title } + personalById.mapValues { it.value.title })
        names.keys.filter { names.getValue(it).contains(term, ignoreCase = true) }.sortedWith(
            compareBy<String> { sharedById[it]?.active == false || personalById[it]?.state == "inactive" }
                .thenByDescending { lastAt[it].orEmpty() }
                .thenBy { names.getValue(it) }
                .thenBy { it },
        )
    }
    Header(title = if (common) "共同群聊" else "群聊", back = back)
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        if (!common) item {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Field(search, { search = it }, "搜索群聊", enabled = true)
            }
        }
        if (results.isEmpty()) item {
            Text(if (term.isEmpty()) "暂无群聊" else "没有找到群聊", Modifier.padding(20.dp))
        }
        items(results, key = { it }) { id ->
            val group = sharedById[id]
            if (group != null) {
                CommonGroupRow(group.title, "只读".takeUnless { group.active }, open = { openShared(id) }) {
                    SharedGroupAvatar(group, model, connected, size = 40)
                }
            } else {
                val personal = personalById.getValue(id)
                CommonGroupRow(personal.title, "已停用".takeIf { personal.state == "inactive" }, open = { open(id) }) {
                    GroupAvatar(avatars = personal.avatars(account, friends), size = 40)
                }
            }
        }
    }
}

@Composable
private fun CommonGroupRow(title: String, detail: String?, open: () -> Unit, avatar: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).clickable(onClick = open).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        avatar()
        Text(title, Modifier.weight(1f).padding(start = 14.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (detail != null) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider(thickness = .5.dp)
}
