package local.aichat.feature

import android.icu.text.AlphabeticIndex
import java.time.Instant
import java.time.OffsetDateTime

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import local.aichat.feature.contacts.PersonRow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import kotlinx.coroutines.launch
import local.aichat.ui.*

@Composable
internal fun TabBar(tab: Int, select: (Int) -> Unit, totalUnread: Int = 0, requests: Int = 0) {
    val labels = listOf("消息", "联系人", "发现", "我")
    val icons =
        listOf(
            Icons.Outlined.ChatBubbleOutline,
            Icons.Outlined.Contacts,
            Icons.Outlined.Explore,
            Icons.Outlined.PersonOutline,
        )
    val selectedIcons = listOf(Icons.Filled.ChatBubble, Icons.Filled.Contacts, Icons.Filled.Explore, Icons.Filled.Person)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.navigationBarsPadding()) {
            HorizontalDivider(thickness = 0.5.dp)
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                labels.forEachIndexed { index, label ->
                    val unread = when (index) {
                        0 -> totalUnread
                        1 -> requests
                        else -> 0
                    }
                    val tint = if (tab == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    Column(
                        modifier =
                            Modifier.weight(1f)
                                .selectable(
                                    selected = tab == index,
                                    role = Role.Tab,
                                    onClick = { select(index) },
                                )
                                .heightIn(min = 54.dp)
                                .padding(vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        BadgedBox(
                            badge = {
                                if (unread > 0)
                                    Badge { Text(if (unread > 99) "99+" else "$unread") }
                            }
                        ) {
                            Icon(if (tab == index) selectedIcons[index] else icons[index],
                                contentDescription = null, tint = tint, modifier = Modifier.size(23.dp))
                        }
                        Text(label, color = tint, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomePage(
    state: AppState,
    model: AppViewModel,
    tab: Int,
    profile: () -> Unit,
    settings: () -> Unit,
    add: () -> Unit,
    presets: () -> Unit,
    open: (String, Boolean) -> Unit,
    openHuman: (String, Boolean) -> Unit,
    requests: () -> Unit,
    createGroup: () -> Unit,
    openGroup: (String) -> Unit,
    moments: () -> Unit,
    search: () -> Unit,
) {
    val titles = listOf("消息", "联系人", "发现", "我")
    var menu by remember { mutableStateOf(false) }
    var contactFilter by rememberSaveable { mutableIntStateOf(0) }
    val messageScroll = rememberLazyListState()
    var visibleHead by remember(state.identityKey) { mutableStateOf<String?>(null) }
    val contactScroll = List(3) { index -> key(index) { rememberLazyListState() } }
    Header(
        title = titles[tab],
        centerTitle = tab != 3,
        wideActions = tab == 0 || tab == 1,
        actions = {
            if (tab == 0 || tab == 1) {
                IconButton(onClick = search) {
                    Icon(Icons.Outlined.Search, contentDescription = "搜索")
                }
            }
            when (tab) {
                0 ->
                    Box {
                        IconButton(onClick = { menu = true }) {
                            Icon(Icons.Outlined.AddCircleOutline, contentDescription = "添加")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("发起群聊") },
                                leadingIcon = {
                                    Icon(Icons.Outlined.GroupAdd, contentDescription = null)
                                },
                                onClick = {
                                    menu = false
                                    createGroup()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("添加好友") },
                                leadingIcon = {
                                    Icon(Icons.Outlined.PersonAdd, contentDescription = null)
                                },
                                onClick = {
                                    menu = false
                                    add()
                                },
                            )
                        }
                    }
                1 ->
                    IconButton(onClick = add) {
                        Icon(Icons.Outlined.PersonAdd, contentDescription = "添加好友")
                    }
            }
        },
    )
    val friends = state.chat.friends.filter { it.state != "revoked" }.associateBy { it.id }
    when (tab) {
        0 -> {
            val groups = state.chat.groups.associateBy { it.id }
            val sharedGroups = state.chat.sharedGroups.associateBy { it.id }
            val failedConversations =
                state.chat.outbox.filter { it.status == "failed" }.map { it.conversationId }.toSet()
            val pendingConversations = state.chat.outbox.map { it.conversationId }.toSet()
            val localActivity = state.chat.outbox.groupBy { it.conversationId }.mapValues { (_, rows) ->
                rows.maxOf { OffsetDateTime.parse(it.createdAt).toInstant() }
            }
            fun activity(id: String, lastAt: String, active: Boolean): Instant {
                val last = OffsetDateTime.parse(lastAt).toInstant()
                if (!active) return last
                return maxOf(
                    last,
                    localActivity[id] ?: Instant.EPOCH,
                    Instant.ofEpochMilli(state.chat.drafts[id]?.updatedAt ?: 0L),
                )
            }
            val conversations =
                state.chat.visibleConversations
                    .filter {
                        it.id in groups || it.id in sharedGroups || it.lastSeq > 0 || it.state == "inactive" ||
                            it.id in state.chat.drafts || it.id in pendingConversations
                    }
                    .sortedByDescending { activity(it.id, it.lastAt, it.state == "active") }
            val head = conversations.firstOrNull()?.id
            LaunchedEffect(head) {
                val previous = visibleHead
                val leading = messageScroll.layoutInfo.visibleItemsInfo.firstOrNull()
                if (head != null && previous != null && previous != head &&
                    leading?.key == previous && messageScroll.firstVisibleItemScrollOffset == 0
                ) {
                    messageScroll.scrollToItem(0)
                }
                visibleHead = head
            }
            val direct = state.chat.contacts.filter { it.visible }.associateBy { it.conversationId }
            if (conversations.isEmpty()) EmptyFriends(add = add)
            else
                LazyColumn(state = messageScroll, modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    items(conversations, key = { it.id }) { conversation ->
                        val friend = friends[conversation.roleId]
                        val group = groups[conversation.id]
                        val shared = sharedGroups[conversation.id]
                        val human = direct[conversation.id]
                        val title = group?.title ?: shared?.title ?: friend?.displayName ?: human?.displayName ?: return@items
                        val muted = conversation.id in state.alerts.muted
                        val preview = if ((group != null || shared != null) && conversation.lastSenderName != null) {
                            val sender = conversation.lastSenderId
                            val name = if (sender == state.profile?.id) "我"
                            else friends[sender]?.remark.orEmpty().ifBlank {
                                state.chat.contacts.firstOrNull { it.id == sender }?.remark.orEmpty()
                            }.ifBlank { conversation.lastSenderName }
                            "$name：${conversation.lastText}"
                        } else conversation.lastText
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        if (group != null || shared != null) openGroup(conversation.id)
                                        else if (friend != null) open(friend.id, true)
                                        else if (human != null) openHuman(human.id, true)
                                    }
                                    .heightIn(min = 68.dp)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(48.dp)) {
                                if (group != null)
                                    GroupAvatar(group.avatars(state.profile, friends))
                                else if (shared != null)
                                    SharedGroupAvatar(shared, model, state.connected)
                                else Avatar(size = 48, imageData = friend?.avatar ?: human?.peer?.avatar)
                                if (conversation.unread > 0 && muted) {
                                    Box(
                                        Modifier.align(Alignment.TopEnd).offset(x = 2.dp, y = (-2).dp)
                                            .size(8.dp)
                                            .background(MaterialTheme.colorScheme.error, RoundedCornerShape(50))
                                            .semantics { contentDescription = "有未读消息" },
                                    )
                                } else if (conversation.unread > 0) {
                                    Text(
                                        text = if (conversation.unread > 99) "99+" else conversation.unread.toString(),
                                        modifier = Modifier.align(Alignment.TopEnd)
                                            .offset(x = 3.dp, y = (-2).dp)
                                            .background(MaterialTheme.colorScheme.error, RoundedCornerShape(12.dp))
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                        color = MaterialTheme.colorScheme.onError,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                    )
                                }
                            }
                            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        title,
                                        modifier = Modifier.weight(1f),
                                        fontSize = 17.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        messageTime(activity(conversation.id, conversation.lastAt, conversation.state == "active").toString()),
                                        modifier = Modifier.padding(start = 8.dp),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                val draft = state.chat.drafts[conversation.id]
                                val failed = conversation.id in failedConversations
                                val pending = conversation.id in pendingConversations
                                val draftText = draft?.text?.takeIf { it.isNotBlank() }
                                    ?: if (draft?.reference != null) "引用消息" else null
                                val colors = MaterialTheme.colorScheme
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = buildAnnotatedString {
                                            if (muted && conversation.unread > 0) append("[${conversation.unread}条] ")
                                            when {
                                                conversation.state in listOf("removed", "archived") ->
                                                    append("[只读] $preview")
                                                conversation.state == "inactive" ->
                                                    append("[已停用] $preview")
                                                draftText != null -> {
                                                    withStyle(SpanStyle(color = colors.error)) { append("[草稿] ") }
                                                    append(draftText)
                                                }
                                                failed -> append("发送失败")
                                                pending -> append("[待发送]")
                                                else -> append(preview)
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                        fontSize = 13.sp,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (failed && conversation.state == "active") {
                                        Icon(
                                            Icons.Outlined.ErrorOutline,
                                            contentDescription = "发送失败",
                                            modifier = Modifier.padding(start = 8.dp).size(16.dp),
                                            tint = colors.error,
                                        )
                                    }
                                    if (muted) {
                                        Icon(
                                            Icons.Outlined.NotificationsOff,
                                            contentDescription = "消息免打扰",
                                            modifier = Modifier.padding(start = 8.dp).size(16.dp),
                                            tint = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 76.dp),
                            thickness = 0.5.dp,
                        )
                    }
                }
        }
        1 -> {
            val incoming = state.chat.contacts.count { it.incoming }
            val collator = remember { java.text.Collator.getInstance(java.util.Locale.SIMPLIFIED_CHINESE) }
            val people = state.chat.contacts.filter { it.active && it.visible }
                .sortedWith { a, b -> collator.compare(a.displayName, b.displayName) }
            val alphabet = remember {
                AlphabeticIndex<String>(java.util.Locale.SIMPLIFIED_CHINESE).buildImmutableIndex()
            }
            val useAlphabet = contactFilter != 2 && people.size >= 40
            val sections = if (useAlphabet) people.groupBy { person ->
                alphabet.getBucket(alphabet.getBucketIndex(person.displayName))?.label ?: "#"
            }.toSortedMap(compareBy({ it.length != 1 || !it[0].isLetter() }, { it }))
            else mapOf("" to people)
            var jump by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                SettingRow(
                    title = "新的朋友",
                    icon = Icons.Outlined.PersonAdd,
                    value = if (incoming > 0) incoming.toString() else "",
                    click = requests,
                )
                Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    OptionSegments(
                        labels = listOf("全部", "真人好友", "AI 好友"),
                        selected = contactFilter,
                        select = { contactFilter = it },
                    )
                }
                if (useAlphabet) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (contactFilter == 0) Text("真人好友", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { jump = true }) { Text("按字母跳转") }
                        DropdownMenu(expanded = jump, onDismissRequest = { jump = false }) {
                            var position = 0
                            for ((letter, members) in sections) {
                                val row = position
                                DropdownMenuItem(text = { Text(letter) }, onClick = {
                                    jump = false
                                    scope.launch { contactScroll[contactFilter].scrollToItem(row) }
                                })
                                position += members.size + 1
                            }
                        }
                    }
                }
                LazyColumn(state = contactScroll[contactFilter], modifier = Modifier.fillMaxWidth().weight(1f)) {
                    if (contactFilter != 2) {
                        if (!useAlphabet && contactFilter == 0 && people.isNotEmpty()) item { ContactSection("真人好友") }
                        for ((letter, members) in sections) {
                            if (useAlphabet) item(key = "letter:$letter") { ContactSection(letter) }
                            items(members, key = { "human:" + it.id }) { person ->
                                PersonRow(
                                    name = person.displayName,
                                    avatar = person.peer.avatar,
                                    open = { openHuman(person.id, false) },
                                ) {
                                    if (person.stopped) Text(
                                        "已停用",
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    if (contactFilter != 1) {
                        if (contactFilter == 0 && friends.isNotEmpty()) item { ContactSection("AI 好友") }
                        items(friends.values.sortedWith { a, b -> collator.compare(a.displayName, b.displayName) },
                              key = { it.id }) { friend ->
                            PersonRow(
                                name = friend.displayName,
                                avatar = friend.avatar,
                                open = { open(friend.id, false) },
                            ) {
                                if (friend.state == "inactive") Text(
                                    "已停用",
                                    modifier = Modifier.padding(start = 8.dp),
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
        2 -> {
            Spacer(Modifier.height(10.dp))
            SettingRow(title = "朋友圈", icon = Icons.Outlined.CameraAlt,
                iconTint = MaterialTheme.colorScheme.primary, click = moments)
        }
        3 -> {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable(onClick = profile)
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(profile = state.profile, size = 64)
                Column(Modifier.weight(1f).padding(horizontal = 18.dp)) {
                    Text(
                        state.profile?.nickname.orEmpty(),
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "账号：${state.profile?.username.orEmpty()}",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = "个人资料",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            SettingRow(title = "角色预设", icon = Icons.Outlined.Style, click = presets)
            Spacer(Modifier.height(12.dp))
            SettingRow(title = "设置", icon = Icons.Outlined.Settings, click = settings)
        }
    }
}

@Composable
private fun ContactSection(title: String) {
    Text(
        title,
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 7.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun EmptyFriends(add: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("和新朋友聊一聊", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        TextButton(onClick = add) { Text("添加好友") }
    }
}
