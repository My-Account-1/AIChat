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
import kotlinx.coroutines.delay
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.Profile
import local.aichat.ui.*
import org.json.JSONObject

@Composable
internal fun SelectGroupMembers(
    state: AppState,
    group: GroupInfo?,
    back: () -> Unit,
    save: (String, Set<String>) -> Unit,
) {
    var title by rememberSaveable(group?.id) { mutableStateOf(group?.title.orEmpty()) }
    var memberSearch by rememberSaveable(group?.id) { mutableStateOf("") }
    var selected by
        rememberSaveable(group?.id) {
            mutableStateOf<List<String>>(
                ArrayList(group?.members.orEmpty().filter { it.active }.map { it.roleId })
            )
        }
    val term = memberSearch.trim()
    val friends = remember(state.chat.friends, group, term) {
        state.chat.friends.filter {
            it.state != "revoked" && it.matchesName(term, group?.groupName(it).orEmpty())
        }.sortedBy(Friend::displayName)
    }
    Header(title = if (group == null) "发起群聊" else "管理成员", back = back)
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
                    Text(
                        friend.displayName,
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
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
    search: () -> Unit,
) {
    var edit by remember { mutableStateOf<EditGroupValue?>(null) }
    var confirmation by remember { mutableStateOf<JSONObject?>(null) }
    var remaining by remember { mutableIntStateOf(0) }
    LaunchedEffect(confirmation) {
        while (confirmation != null && remaining > 0) {
            delay(1000)
            remaining--
        }
    }
    val friends = state.chat.friends.associateBy { it.id }
    val active = remember(group.members) { group.members.filter { it.active } }
    var memberSearch by rememberSaveable(group.id) { mutableStateOf("") }
    val term = memberSearch.trim()
    val found = active.filter { member -> friends[member.roleId]?.matchesName(term, member.nickname) == true }
    Header(title = "群聊信息", back = back)
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        item {
            SettingRow("查找聊天记录", click = search)
            SettingRow("管理成员", value = active.size.toString(), click = manage)
            HorizontalDivider(thickness = .5.dp)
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
            SwitchRow(
                "消息免打扰",
                checked = group.id in state.alerts.muted,
                enabled = true,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
            ) { model.setMuted(group.id, it) }
            SwitchRow(
                "允许 AI 自主交流",
                checked = group.allowAutonomy,
                enabled = !state.busy,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
            ) { model.groupAutonomy(group.id, enabled = it) }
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
                    model.requestDissolution(group.id) {
                        remaining = kotlin.math.ceil(it.getDouble("wait_seconds")).toInt()
                        confirmation = it
                    }
                },
            ) {
                Text("解散群聊", color = MaterialTheme.colorScheme.error)
            }
        }
        if (active.size >= 8 || memberSearch.isNotEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(16.dp)) {
                    Field(memberSearch, { memberSearch = it }, "搜索群成员", enabled = true)
                }
            }
        }
        if (term.isNotEmpty() && found.isEmpty()) item {
            Text("没有匹配的群成员", modifier = Modifier.padding(20.dp))
        }
        items(found, key = { it.roleId }) { member ->
            val friend = friends[member.roleId] ?: return@items
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).heightIn(min = 56.dp).clickable { profile(friend.id) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(size = 34, imageData = friend.avatar)
                    Text(
                        group.displayName(friend),
                        Modifier.weight(1f).padding(start = 12.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(
                    onClick = {
                        edit =
                            EditGroupValue("群昵称", member.nickname) {
                                model.groupNickname(group.id, friend.id, it)
                            }
                    },
                    enabled = !state.busy,
                ) {
                    Text("群昵称")
                }
            }
            HorizontalDivider(Modifier.padding(start = 62.dp), thickness = .5.dp)
        }
    }
    edit?.let { field ->
        var value by remember(field) { mutableStateOf(field.value) }
        AlertDialog(
            onDismissRequest = { edit = null },
            title = { Text(field.title) },
            text = { Field(value, { value = it.take(64) }, field.title, enabled = true) },
            confirmButton = {
                TextButton(
                    enabled = field.optional || value.isNotBlank(),
                    onClick = {
                        edit = null
                        field.save(value.trim())
                    },
                ) {
                    Text("保存")
                }
            },
            dismissButton = { TextButton(onClick = { edit = null }) { Text("取消") } },
        )
    }
    confirmation?.let { token ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text("解散群聊？") },
            text = { Text("解散后会从消息列表移除该群。") },
            confirmButton = {
                TextButton(
                    enabled = remaining == 0 && !state.busy,
                    onClick = {
                        confirmation = null
                        model.dissolveGroup(group.id, token.getString("confirmation_id"))
                    },
                ) {
                    Text(
                        if (remaining == 0) "确认解散" else "确认解散（$remaining）",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("取消") } },
        )
    }
}

@Composable
internal fun CommonGroups(
    groups: List<GroupInfo>,
    friends: Map<String, Friend>,
    account: Profile?,
    back: () -> Unit,
    open: (String) -> Unit,
) {
    Header(title = "共同群聊", back = back)
    LazyColumn(Modifier.fillMaxSize()) {
        items(groups, key = { it.id }) { group ->
            Row(
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable { open(group.id) }
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GroupAvatar(avatars = group.avatars(account, friends), size = 40)
                Text(
                    group.title,
                    Modifier.weight(1f).padding(start = 14.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (group.state == "inactive")
                    Text("已停用", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(thickness = .5.dp)
        }
    }
}
