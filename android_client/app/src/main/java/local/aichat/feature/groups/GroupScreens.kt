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
import java.util.UUID
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.DestructiveAction
import local.aichat.data.AccountScope
import local.aichat.data.ChatSummary
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.Profile
import local.aichat.data.SharedGroup
import local.aichat.ui.*
import org.json.JSONObject

private fun validGroupSelection(selected: Collection<String>, validIds: Set<String>): Set<String> =
    selected.filterTo(LinkedHashSet()) { it in validIds }

private data class PendingRoleNickname(
    val intentId: String,
    val account: AccountScope,
    val groupId: String,
    val roleId: String,
    val initialNickname: String,
)

private data class PendingGroupEdit(
    val intentId: String,
    val account: AccountScope,
    val groupId: String,
    val field: String,
    val title: String,
    val initialValue: String,
    val optional: Boolean,
)

private enum class EditSubmitResult { Accepted, Busy, Invalid }

@Composable
internal fun SelectGroupMembers(
    state: AppState,
    busy: Boolean,
    group: GroupInfo?,
    model: AppViewModel? = null,
    back: () -> Unit,
    rename: ((AccountScope, String, String) -> Boolean)? = null,
    save: (title: String, added: Set<String>, removed: Set<String>) -> Unit,
) {
    val identity = state.identityKey
    val targetGroupId = group?.id
    var title by rememberSaveable(identity, targetGroupId) { mutableStateOf(group?.title.orEmpty()) }
    var memberSearch by rememberSaveable(identity, targetGroupId) { mutableStateOf("") }
    var pendingNickname by remember(state.accountScope, targetGroupId) {
        mutableStateOf<PendingRoleNickname?>(null)
    }
    var additions by rememberSaveable(identity, targetGroupId) { mutableStateOf(arrayListOf<String>()) }
    var removals by rememberSaveable(identity, targetGroupId) { mutableStateOf(arrayListOf<String>()) }
    val activeIds = remember(group) {
        group?.members.orEmpty().filter { it.active }.mapTo(HashSet()) { it.roleId }
    }
    val term = memberSearch.trim()
    val candidates = remember(state.chat.friends) {
        state.chat.friends.filter { it.state != "revoked" }.sortedBy(Friend::displayName)
    }
    val validIds = remember(candidates) { candidates.mapTo(HashSet()) { it.id } }
    val effectiveSelected = remember(activeIds, additions, removals, validIds) {
        validGroupSelection(activeIds + additions - removals.toSet(), validIds)
    }
    val latestIdentity by rememberUpdatedState(identity)
    val latestTargetGroupId by rememberUpdatedState(targetGroupId)
    val latestActiveIds by rememberUpdatedState(activeIds)
    val latestValidIds by rememberUpdatedState(validIds)
    val latestBusy by rememberUpdatedState(busy)
    val latestSave by rememberUpdatedState(save)
    val latestRename by rememberUpdatedState(rename)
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
                Field(title, { title = it.take(64) }, "群聊名称", enabled = !busy)
            }
        }
        Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp)) {
            Field(memberSearch, { memberSearch = it }, "搜索好友", enabled = !busy)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
            if (friends.isEmpty()) item {
                Text(if (term.isBlank()) "还没有可选好友" else "没有匹配的好友", modifier = Modifier.padding(20.dp))
            }
            items(friends, key = { it.id }) { friend ->
                val checked = friend.id in effectiveSelected
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .toggleable(value = checked, enabled = !busy, role = Role.Checkbox) {
                            value ->
                            if (!latestBusy && latestIdentity == identity && latestTargetGroupId == targetGroupId &&
                                friend.id in latestValidIds
                            ) {
                                val id = friend.id
                                val active = id in latestActiveIds
                                additions = ArrayList(if (value && !active) additions.toSet() + id else additions - id)
                                removals = ArrayList(if (!value && active) removals.toSet() + id else removals - id)
                            }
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
                    if (rename != null && model != null && group?.members?.any { it.roleId == friend.id && it.active } == true) {
                        TextButton(
                            onClick = {
                                val pageAccount = state.accountScope ?: return@TextButton
                                val live = model.state.value
                                val account = live.accountScope ?: return@TextButton
                                if (account !== pageAccount || !model.isCurrentAccount(account)) return@TextButton
                                val liveGroup = live.chat.groups.firstOrNull {
                                    it.id == group.id && it.state != "dissolved"
                                } ?: return@TextButton
                                val liveMember = liveGroup.members.firstOrNull {
                                    it.roleId == friend.id && it.active
                                } ?: return@TextButton
                                if (live.chat.friends.none { it.id == friend.id && it.state != "revoked" }) return@TextButton
                                pendingNickname = PendingRoleNickname(
                                    intentId = UUID.randomUUID().toString(),
                                    account = account,
                                    groupId = liveGroup.id,
                                    roleId = friend.id,
                                    initialNickname = liveMember.nickname,
                                )
                            },
                            enabled = !busy,
                        ) {
                            Text("群昵称")
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(start = 86.dp), thickness = .5.dp)
            }
        }
        Box(Modifier.padding(16.dp)) {
            PrimaryButton(
                text = if (group == null) "创建群聊（${effectiveSelected.size}）" else "保存成员（${effectiveSelected.size}）",
                busy = busy,
                enabled = !busy && (group != null || (title.isNotBlank() && effectiveSelected.isNotEmpty())),
                click = {
                    if (!latestBusy && latestIdentity == identity && latestTargetGroupId == targetGroupId) {
                        val added = validGroupSelection(additions, latestValidIds)
                        val removed = validGroupSelection(removals, latestValidIds)
                        if (targetGroupId != null || (title.isNotBlank() && added.isNotEmpty())) {
                            latestSave(title.trim(), added, removed)
                        }
                    }
                },
            )
        }
    }
    if (model != null) {
        fun isRoleNicknameValid(current: AppState, intent: PendingRoleNickname): Boolean {
            if (current.accountScope !== intent.account || !model.isCurrentAccount(intent.account)) return false
            val liveGroup = current.chat.groups.firstOrNull {
                it.id == intent.groupId && it.state != "dissolved"
            } ?: return false
            val activeMember = liveGroup.members.any { it.roleId == intent.roleId && it.active }
            val activeRole = current.chat.friends.any { it.id == intent.roleId && it.state != "revoked" }
            return activeMember && activeRole
        }
        fun clearNickname(intent: PendingRoleNickname) {
            if (pendingNickname?.intentId == intent.intentId) pendingNickname = null
        }
        val activeNickname = pendingNickname?.takeIf { isRoleNicknameValid(state, it) }
        LaunchedEffect(pendingNickname, activeNickname) {
            val stale = pendingNickname
            if (stale != null && activeNickname == null) clearNickname(stale)
        }
        activeNickname?.let { intent ->
            EditGroupDialog(
                field = EditGroupValue(
                    intentId = intent.intentId,
                    title = "群昵称",
                    value = intent.initialNickname,
                ) { trimmed ->
                    if (pendingNickname?.intentId != intent.intentId || !isRoleNicknameValid(model.state.value, intent)) {
                        EditSubmitResult.Invalid
                    } else {
                        val accepted = latestRename?.invoke(intent.account, intent.roleId, trimmed) == true
                        when {
                            accepted -> EditSubmitResult.Accepted
                            !isRoleNicknameValid(model.state.value, intent) -> EditSubmitResult.Invalid
                            else -> EditSubmitResult.Busy
                        }
                    }
                },
                dismiss = { clearNickname(intent) },
                busy = busy,
            )
        }
    }
}

private data class EditGroupValue(
    val intentId: String,
    val title: String,
    val value: String,
    val optional: Boolean = true,
    val submit: (String) -> EditSubmitResult,
)

@Composable
internal fun GroupSettings(
    origin: ActionOrigin,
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
    val busy = state.isBusy(ActionTarget.Group(group.id))
    var pendingEdit by remember(state.accountScope, group.id) { mutableStateOf<PendingGroupEdit?>(null) }
    fun isGroupEditValid(current: AppState, intent: PendingGroupEdit): Boolean =
        current.accountScope === intent.account &&
            model.isCurrentAccount(intent.account) &&
            current.chat.groups.any { it.id == intent.groupId && it.state != "dissolved" }
    fun clearEdit(intent: PendingGroupEdit) {
        if (pendingEdit?.intentId == intent.intentId) pendingEdit = null
    }
    fun openEdit(field: String, title: String, optional: Boolean = true) {
        val pageAccount = state.accountScope ?: return
        val live = model.state.value
        val account = live.accountScope ?: return
        if (account !== pageAccount || !model.isCurrentAccount(account)) return
        val liveGroup = live.chat.groups.firstOrNull {
            it.id == group.id && it.state != "dissolved"
        } ?: return
        val initialValue = if (field == "title") liveGroup.title else liveGroup.userNickname
        pendingEdit = PendingGroupEdit(
            intentId = UUID.randomUUID().toString(),
            account = account,
            groupId = liveGroup.id,
            field = field,
            title = title,
            initialValue = initialValue,
            optional = optional,
        )
    }
    val activeEdit = pendingEdit?.takeIf { isGroupEditValid(state, it) }
    LaunchedEffect(pendingEdit, activeEdit) {
        val stale = pendingEdit
        if (stale != null && activeEdit == null) clearEdit(stale)
    }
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
                click = { openEdit(field = "title", title = "群聊名称", optional = false) },
            )
            SettingRow(
                "我在本群的昵称",
                value = group.userNickname,
                click = { openEdit(field = "user_nickname", title = "我在本群的昵称") },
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
                enabled = !busy,
                modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
            ) { model.groupAutonomy(origin = origin, id = group.id, enabled = it) }
        }
        item {
            Spacer(Modifier.height(12.dp))
            SettingRow(
                if (group.state == "inactive") "取消停用" else "停用群聊",
                click = { model.groupActive(origin = origin, id = group.id, active = group.state == "inactive") },
            )
            Spacer(Modifier.height(12.dp))
            TextButton(
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).height(56.dp),
                enabled = !busy,
                onClick = {
                    state.accountScope?.let { model.requestDissolution(account = it, origin = origin, id = group.id) }
                },
            ) {
                Text("解散群聊", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    activeEdit?.let { intent ->
        EditGroupDialog(
            field = EditGroupValue(
                intentId = intent.intentId,
                title = intent.title,
                value = intent.initialValue,
                optional = intent.optional,
            ) { trimmed ->
                if (pendingEdit?.intentId != intent.intentId || !isGroupEditValid(model.state.value, intent)) {
                    EditSubmitResult.Invalid
                } else {
                    val accepted = model.groupField(
                        origin = origin,
                        id = intent.groupId,
                        field = intent.field,
                        value = trimmed,
                        account = intent.account,
                    )
                    when {
                        accepted -> EditSubmitResult.Accepted
                        !isGroupEditValid(model.state.value, intent) -> EditSubmitResult.Invalid
                        else -> EditSubmitResult.Busy
                    }
                }
            },
            dismiss = { clearEdit(intent) },
            busy = busy,
        )
    }
    PendingDestructiveDialog(
        state = state, model = model, origin = origin,
        action = DestructiveAction.DissolveGroup, targetId = group.id,
        text = "解散后会从消息列表移除该群。",
    )
}

@Composable
private fun EditGroupDialog(field: EditGroupValue, dismiss: () -> Unit, busy: Boolean) {
    var value by remember(field.intentId) { mutableStateOf(field.value) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(field.title) },
        text = { Field(value, { value = it.take(64) }, field.title, enabled = !busy) },
        confirmButton = {
            TextButton(enabled = !busy && (field.optional || value.isNotBlank()), onClick = {
                when (field.submit(value.trim())) {
                    EditSubmitResult.Accepted, EditSubmitResult.Invalid -> dismiss()
                    EditSubmitResult.Busy -> Unit
                }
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
