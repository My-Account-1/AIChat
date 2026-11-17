package local.aichat.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.launch
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ChatMessage
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.MessageLinks
import local.aichat.ui.*

private fun startsMessageGroup(message: ChatMessage, older: ChatMessage?): Boolean {
    if (older == null) return true
    val current = OffsetDateTime.parse(message.createdAt)
    val previous = OffsetDateTime.parse(older.createdAt)
    val zone = ZoneId.systemDefault()
    return current.atZoneSameInstant(zone).toLocalDate() !=
        previous.atZoneSameInstant(zone).toLocalDate() ||
        Duration.between(previous, current).toMinutes() >= 5
}

internal sealed interface ConversationTarget {
    val id: String
    val title: String
    val state: String

    data class Direct(val friend: Friend) : ConversationTarget {
        override val id
            get() = friend.conversationId

        override val title
            get() = friend.displayName

        override val state
            get() = friend.state
    }

    data class Group(val group: GroupInfo) : ConversationTarget {
        override val id
            get() = group.id

        override val title
            get() = group.title

        override val state
            get() = group.state
    }
}

@Composable
internal fun ConversationPage(
    state: AppState,
    target: ConversationTarget,
    model: AppViewModel,
    back: () -> Unit,
    profile: () -> Unit,
    initialMessageId: String? = null,
    memberProfile: (String) -> Unit = {},
) {
    val conversationId = target.id
    val group = (target as? ConversationTarget.Group)?.group
    val direct = (target as? ConversationTarget.Direct)?.friend
    val friends = state.chat.friends.associateBy { it.id }
    val participants =
        group?.members.orEmpty().filter { it.active }.mapNotNull { friends[it.roleId] }
    fun name(id: String, fallback: String): String {
        val account = state.profile
        if (account != null && id == account.id)
            return group?.userNickname.orEmpty().ifBlank { account.nickname }
        val friend = friends[id] ?: return fallback
        return group?.displayName(friend) ?: friend.displayName
    }
    var quote by rememberSaveable(conversationId) { mutableStateOf<String?>(null) }
    var selectedMentions by
        rememberSaveable(conversationId) { mutableStateOf(arrayListOf<String>()) }
    var mentionPicker by remember { mutableStateOf(false) }
    var actionMessage by remember { mutableStateOf<ChatMessage?>(null) }
    val scope = rememberCoroutineScope()

    var text by
        rememberSaveable(state.identityKey, conversationId) {
            mutableStateOf(state.chat.drafts[conversationId].orEmpty())
        }
    val messages = state.chat.messages.filter { it.conversationId == conversationId }
    val outbox = state.chat.outbox.filter { it.conversationId == conversationId }
    val displayed = (messages + outbox).reversed()
    val initialIndex = displayed.indexOfFirst { it.id == initialMessageId }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex.coerceAtLeast(0))
    var pendingAnchor by remember(initialMessageId) { mutableStateOf(initialMessageId != null) }
    var latestId by remember { mutableStateOf(displayed.firstOrNull()?.id) }
    val bottomVisible by remember { derivedStateOf { !list.canScrollBackward } }
    val summary = state.chat.conversations.firstOrNull { it.id == conversationId }
    val latest = messages.lastOrNull()?.seq ?: 0L
    LaunchedEffect(initialIndex) {
        if (pendingAnchor && initialIndex >= 0) {
            list.scrollToItem(initialIndex)
            pendingAnchor = false
        }
    }
    LaunchedEffect(displayed.firstOrNull()?.id) {
        val next = displayed.firstOrNull()?.id
        if (
            next != latestId &&
                !pendingAnchor &&
                next != null &&
                (bottomVisible || list.firstVisibleItemIndex == 1)
        ) {
            list.scrollToItem(0)
        }
        latestId = next
    }
    LaunchedEffect(latest, bottomVisible, summary?.readSeq, state.connected) {
        if (state.connected && bottomVisible && latest > (summary?.readSeq ?: 0))
            model.markRead(conversationId, latest)
    }
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                target.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (conversationId in state.typing && target.state == "active")
                Text(
                    "对方正在输入…",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
        IconButton(onClick = profile) {
            Icon(
                Icons.Outlined.MoreHoriz,
                contentDescription = if (group == null) "好友资料" else "群聊信息",
            )
        }
    }
    HorizontalDivider(thickness = 0.5.dp)
    Column(Modifier.fillMaxSize().imePadding()) {
        if (target.state == "inactive") {
            Row(
                Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (group == null) "已停用联系" else "群聊已停用",
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = {
                        if (group != null) model.groupActive(group.id, true)
                        else if (direct != null) model.contact(direct.id, true)
                    },
                    enabled = !state.busy,
                ) {
                    Text("取消停用")
                }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            reverseLayout = true,
            verticalArrangement = Arrangement.Top,
            state = list,
            contentPadding = PaddingValues(top = 8.dp, bottom = 14.dp),
        ) {
            itemsIndexed(displayed, key = { _, message -> message.id }) { index, message ->
                val older = displayed.getOrNull(index + 1)
                Column {
                    if (startsMessageGroup(message, older)) {
                        Box(
                            Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                messageTime(message.createdAt, includeTime = true),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp,
                            )
                        }
                    }
                    val actor = friends[message.senderId] ?: direct
                    val sender = name(message.senderId, message.senderName)
                    val reference = displayed.firstOrNull { it.id == message.links.reference }
                    MessageRow(
                        state = state,
                        actor = actor,
                        sender = sender,
                        showSender = group != null,
                        message = message,
                        nudgeName =
                            message.links.nudge?.let { name(it, message.text.removePrefix("拍了拍")) },
                        reference =
                            reference?.let { "${name(it.senderId, it.senderName)}：${it.text}" },
                        onReference =
                            reference?.let { source ->
                                {
                                    scope.launch {
                                        list.scrollToItem(
                                            displayed.indexOfFirst { it.id == source.id }
                                        )
                                    }
                                    Unit
                                }
                            },
                        actions =
                            if (message.status == "sent" && target.state == "active")
                                ({ actionMessage = message })
                            else null,
                        profile =
                            if (group != null && actor != null) ({ memberProfile(actor.id) })
                            else null,
                        retry = { model.retryMessage(message.id) },
                    )
                }
            }
        }
        summary?.replyError?.let { error ->
            Row(
                Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    error,
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                )
                TextButton(
                    onClick = { model.retryReply(conversationId) },
                    enabled = target.state == "active" && !state.busy,
                ) {
                    Text("重试")
                }
            }
        }
        if (target.state == "active") {
            quote?.let { id ->
                val source = messages.firstOrNull { it.id == id }
                if (source != null) {
                    Row(
                        Modifier.fillMaxWidth().background(ToolbarGray).padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${name(source.senderId, source.senderName)}：${source.text}",
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        IconButton(onClick = { quote = null }) {
                            Icon(Icons.Outlined.Close, contentDescription = "取消引用")
                        }
                    }
                }
            }
            MessageComposer(
                text = text,
                change = {
                    val incoming = it.take(8000)
                    if (group != null && incoming.endsWith("@") && !text.endsWith("@"))
                        mentionPicker = true
                    text = incoming
                    model.draft(conversationId, text)
                },
                mention = if (participants.isNotEmpty()) ({ mentionPicker = true }) else null,
                send = {
                    val links =
                        MessageLinks(
                            mentioned =
                                participants
                                    .filter {
                                        it.id in selectedMentions &&
                                            group != null &&
                                            text.contains("@${group.groupName(it)}")
                                    }
                                    .map { it.id }
                                    .toSet(),
                            reference = quote,
                        )
                    val value = text
                    text = ""
                    quote = null
                    selectedMentions = arrayListOf()
                    model.send(conversationId, value, links)
                    scope.launch { if (displayed.isNotEmpty()) list.scrollToItem(0) }
                },
            )
        }
    }
    if (mentionPicker && group != null) {
        AlertDialog(
            onDismissRequest = { mentionPicker = false },
            title = { Text("提及成员") },
            text = {
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(participants, key = { it.id }) { member ->
                        SettingRow(
                            group.groupName(member),
                            click = {
                                text =
                                    (text.removeSuffix("@") + "@${group.groupName(member)} ").take(
                                        8000
                                    )
                                selectedMentions =
                                    ArrayList((selectedMentions + member.id).distinct())
                                model.draft(conversationId, text)
                                mentionPicker = false
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { mentionPicker = false }) { Text("取消") } },
        )
    }
    actionMessage?.let { message ->
        val nudgeTarget =
            if (message.senderKind == "role") friends[message.senderId] ?: direct else null
        AlertDialog(
            onDismissRequest = { actionMessage = null },
            title = { Text("消息操作") },
            text = {
                Column {
                    SettingRow(
                        "引用",
                        click = {
                            quote = message.id
                            actionMessage = null
                        },
                    )
                    if (
                        nudgeTarget != null &&
                            (group == null || participants.any { it.id == nudgeTarget.id })
                    ) {
                        SettingRow(
                            "拍一拍",
                            click = {
                                model.send(conversationId, "", MessageLinks(nudge = nudgeTarget.id))
                                actionMessage = null
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { actionMessage = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun MessageComposer(
    text: String,
    change: (String) -> Unit,
    send: () -> Unit,
    mention: (() -> Unit)?,
) {
    HorizontalDivider(thickness = 0.5.dp)
    Row(
        Modifier.fillMaxWidth()
            .background(ToolbarGray)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        if (mention != null) {
            IconButton(onClick = mention) { Text("@", style = MaterialTheme.typography.titleLarge) }
        }
        BasicTextField(
            value = text,
            onValueChange = change,
            modifier = Modifier.weight(1f).semantics { contentDescription = "消息" },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color(0xFF191919)),
            cursorBrush = SolidColor(ChatGreen),
            maxLines = 5,
            decorationBox = { field ->
                Box(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .background(Color.White, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    field()
                }
            },
        )
        Button(
            onClick = send,
            enabled = text.isNotBlank(),
            modifier = Modifier.height(48.dp),
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 14.dp),
        ) {
            Text("发送")
        }
    }
}

@Composable
private fun MessageRow(
    state: AppState,
    actor: Friend?,
    sender: String,
    showSender: Boolean,
    message: ChatMessage,
    nudgeName: String?,
    reference: String?,
    onReference: (() -> Unit)?,
    actions: (() -> Unit)?,
    profile: (() -> Unit)?,
    retry: () -> Unit,
) {
    val own = message.senderKind == "user"
    val bubbleActions =
        if (actions == null) Modifier
        else Modifier.combinedClickable(onClick = {}, onLongClick = actions)
    if (nudgeName != null) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${if (own) "你" else sender}拍了拍$nudgeName",
                modifier = bubbleActions,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
            if (message.status == "failed") TextButton(onClick = retry) { Text("重试") }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = if (own) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!own) {
            Box(if (profile == null) Modifier else Modifier.clickable(onClick = profile)) {
                Avatar(size = 38, imageData = actor?.avatar)
            }
            Spacer(Modifier.width(10.dp))
        }
        if (own && message.status != "sent") {
            Box(Modifier.width(36.dp).heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
                if (message.status == "failed")
                    IconButton(onClick = retry) {
                        Icon(
                            Icons.Outlined.ErrorOutline,
                            contentDescription = "发送失败，点击重试",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                else CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 1.5.dp)
            }
        }
        Column(
            Modifier.weight(1f, fill = false).widthIn(max = 264.dp),
            horizontalAlignment = if (own) Alignment.End else Alignment.Start,
        ) {
            if (!own && showSender) {
                Text(
                    sender,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
            }
            Box(
                Modifier.background(
                        if (own) OutgoingBubble else Color.White,
                        RoundedCornerShape(
                            topStart = if (own) 10.dp else 4.dp,
                            topEnd = if (own) 4.dp else 10.dp,
                            bottomEnd = 10.dp,
                            bottomStart = 10.dp,
                        ),
                    )
                    .then(bubbleActions)
                    .padding(horizontal = 12.dp, vertical = 9.dp)
            ) {
                Text(message.text, fontSize = 16.sp)
            }
            if (reference != null) {
                Text(
                    reference,
                    Modifier.padding(top = 3.dp)
                        .background(ToolbarGray, RoundedCornerShape(6.dp))
                        .then(
                            if (onReference == null) Modifier
                            else Modifier.clickable(onClick = onReference)
                        )
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (own) {
            Spacer(Modifier.width(10.dp))
            Avatar(profile = state.profile, size = 38)
        }
    }
}
