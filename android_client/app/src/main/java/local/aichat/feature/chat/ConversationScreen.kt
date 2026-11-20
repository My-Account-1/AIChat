package local.aichat.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.launch
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ChatDraft
import local.aichat.data.ChatMessage
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.MediaAsset
import local.aichat.data.MediaInput
import local.aichat.data.HumanContact
import local.aichat.data.ContactChange
import local.aichat.data.MessageLinks
import local.aichat.platform.voiceInput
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

    data class Human(val contact: HumanContact) : ConversationTarget {
        override val id get() = checkNotNull(contact.conversationId)
        override val title get() = contact.displayName
        override val state get() = contact.state
    }
}

private const val MessageLimit = 8000

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationPage(
    state: AppState,
    target: ConversationTarget,
    model: AppViewModel,
    back: () -> Unit,
    profile: () -> Unit,
    search: (() -> Unit)? = null,
    initialMessageId: String? = null,
    memberProfile: (String) -> Unit = {},
) {
    val conversationId = target.id
    val group = (target as? ConversationTarget.Group)?.group
    val direct = (target as? ConversationTarget.Direct)?.friend
    val human = (target as? ConversationTarget.Human)?.contact
    val friends = remember(state.chat.friends) { state.chat.friends.associateBy { it.id } }
    val participants =
        remember(group, friends) {
            group?.members.orEmpty().filter { it.active }.mapNotNull { friends[it.roleId] }
        }
    val participantIds = remember(participants) { participants.map { it.id }.toSet() }
    fun name(id: String, fallback: String): String {
        val account = state.profile
        if (account != null && id == account.id)
            return group?.userNickname.orEmpty().ifBlank { account.nickname }
        if (human != null && id == human.id) return human.displayName
        val friend = friends[id] ?: return fallback
        return group?.displayName(friend) ?: friend.displayName
    }
    var mentionPicker by remember { mutableStateOf(false) }
    var focusComposer by remember { mutableStateOf(false) }
    var voiceMode by remember(conversationId) { mutableStateOf(false) }
    var mediaPanel by remember(conversationId) { mutableStateOf<ComposerPanel?>(null) }
    var previewAsset by remember(conversationId) { mutableStateOf<MediaAsset?>(null) }
    val playback = rememberVoicePlayback()
    var actionMessage by remember { mutableStateOf<ChatMessage?>(null) }
    val scope = rememberCoroutineScope()
    val fieldFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    var draft by
        remember(state.identityKey, conversationId) {
            mutableStateOf(state.chat.drafts[conversationId] ?: ChatDraft())
        }
    var editor by
        remember(state.identityKey, conversationId) {
            mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length)))
        }
    fun edit(value: ChatDraft) {
        draft = value
        model.draft(conversationId, value)
    }

    fun mention(member: Friend, room: GroupInfo) {
        voiceMode = false
        mediaPanel = null
        val updated =
            draft.mention(
                roleId = member.id,
                name = room.groupName(member),
                start = editor.selection.min,
                end = editor.selection.max,
                maxLength = MessageLimit,
            )
        if (updated != draft) {
            editor = TextFieldValue(updated.text, TextRange(updated.mentions.last().end + 1))
            edit(updated)
            focusComposer = true
        }
    }

    fun nudge(roleId: String) {
        model.send(conversationId, "", MessageLinks(nudge = roleId))
    }

    LaunchedEffect(focusComposer, mentionPicker, target.state) {
        if (focusComposer && !mentionPicker && target.state == "active" && !voiceMode) {
            fieldFocus.requestFocus()
            keyboard?.show()
            focusComposer = false
        }
    }
    val messages = state.chat.messagesByConversation[conversationId].orEmpty()
    val outbox =
        remember(state.chat.outbox, conversationId) {
            state.chat.outbox.filter { it.conversationId == conversationId }
        }
    val displayed = remember(messages, outbox) { (messages + outbox).asReversed() }
    val messageIndex =
        remember(displayed) {
            displayed.mapIndexed { index, message -> message.id to index }.toMap()
        }
    val initialIndex = messageIndex[initialMessageId] ?: -1
    val list = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex.coerceAtLeast(0))
    var pendingAnchor by rememberSaveable(conversationId, initialMessageId) {
        mutableStateOf(initialMessageId != null)
    }
    var latestId by remember { mutableStateOf(displayed.firstOrNull()?.id) }
    var followSentMessage by remember(conversationId) { mutableStateOf(false) }
    val bottomVisible by remember {
        derivedStateOf { !list.canScrollBackward && list.layoutInfo.visibleItemsInfo.isNotEmpty() }
    }
    val summary = state.chat.conversations.firstOrNull { it.id == conversationId }
    val latest = messages.lastOrNull()?.seq ?: 0L
    fun send(asset: MediaAsset? = null) {
        val consumeDraft = asset == null
        val value = if (consumeDraft) draft else ChatDraft()
        val links =
            MessageLinks(
                mentioned = value.mentions.map { it.roleId }.toSet() intersect participantIds,
                reference = value.reference,
                asset = asset,
            )
        followSentMessage = true
        model.send(conversationId, value.text, links, consumeDraft = consumeDraft)
        if (consumeDraft) {
            draft = ChatDraft()
            editor = TextFieldValue()
        }
    }
    fun upload(kind: String, source: () -> MediaInput, settled: (Boolean) -> Unit = {}) {
        model.uploadMedia(kind, source, settled = settled) { asset ->
            send(asset)
        }
    }
    fun togglePanel(next: ComposerPanel) {
        if (mediaPanel == next) {
            mediaPanel = null
            if (next == ComposerPanel.Stickers && !voiceMode) focusComposer = true
        } else {
            keyboard?.hide()
            focusManager.clearFocus()
            mediaPanel = next
        }
    }
    BackHandler(enabled = mediaPanel != null && target.state == "active") { mediaPanel = null }
    LaunchedEffect(initialIndex) {
        if (pendingAnchor && initialIndex >= 0) {
            list.scrollToItem(initialIndex)
            pendingAnchor = false
        }
    }
    LaunchedEffect(displayed.firstOrNull()?.id) {
        val next = displayed.firstOrNull()?.id
        val firstVisible =
            list.layoutInfo.visibleItemsInfo.firstOrNull {
                it.index == list.firstVisibleItemIndex
            }
        val wasFollowing = firstVisible?.key == latestId && list.firstVisibleItemScrollOffset == 0
        val ownSend = followSentMessage && displayed.firstOrNull()?.senderId == state.profile?.id
        if (
            next != latestId &&
                next != null &&
                (ownSend || (!pendingAnchor && (bottomVisible || wasFollowing)))
        ) {
            list.scrollToItem(0)
            if (ownSend) followSentMessage = false
        }
        latestId = next
    }
    LaunchedEffect(latest, bottomVisible, pendingAnchor, summary?.readSeq, state.connected) {
        if (state.connected && bottomVisible && !pendingAnchor && latest > (summary?.readSeq ?: 0))
            model.markRead(conversationId, latest)
    }
    Header(
        title = target.title,
        back = back,
        subtitle =
            if (conversationId in state.typing && target.state == "active") "对方正在输入…" else null,
        wideActions = search != null,
        titleEnd = {
            if (group != null) {
                Text("(${participants.size + 1})", style = MaterialTheme.typography.titleMedium)
            }
            if (conversationId in state.alerts.muted) {
                Icon(
                    Icons.Outlined.NotificationsOff,
                    contentDescription = "消息免打扰",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        actions = {
            if (search != null) {
                IconButton(onClick = search) {
                    Icon(Icons.Outlined.Search, contentDescription = "查找聊天记录")
                }
            }
            IconButton(onClick = profile) {
                Icon(
                    Icons.Outlined.MoreHoriz,
                    contentDescription = if (group == null) "好友资料" else "群聊信息",
                )
            }
        },
    )
    HorizontalDivider(thickness = 0.5.dp)
    Column(Modifier.fillMaxSize().imePadding()) {
        if (target.state in listOf("inactive", "removed")) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    .background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when {
                        target.state == "removed" -> "你们已不是好友"
                        group != null -> "群聊已停用"
                        else -> "已停用联系"
                    },
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (target.state == "inactive" && (human == null || human.stoppedByMe)) {
                    TextButton(
                        onClick = {
                            if (group != null) model.groupActive(group.id, true)
                            else if (direct != null) model.contact(direct.id, true)
                            else if (human != null) model.changeContact(human, ContactChange.Resume)
                        },
                        enabled = !state.busy,
                    ) {
                        Text("取消停用")
                    }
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
                    val actionActor = actor?.takeIf {
                        target.state == "active" && (group == null || it.id in participantIds)
                    }
                    val sender = name(message.senderId, message.senderName)
                    val reference = messageIndex[message.links.reference]
                    val quotedMessage = reference?.let(displayed::get)
                    MessageRow(
                        owner = state.profile,
                        senderAvatar = human?.peer?.avatar ?: actor?.avatar,
                        sender = sender,
                        showSender = group != null,
                        message = message,
                        nudgeName =
                            message.links.nudge?.let { name(it, message.text.removePrefix("拍了拍")) },
                        reference =
                            quotedMessage?.let {
                                "${name(it.senderId, it.senderName)}：${it.text.ifBlank { it.links.asset?.preview.orEmpty() }}"
                            },
                        onReference =
                            reference?.let { position ->
                                {
                                    scope.launch { list.scrollToItem(position) }
                                    Unit
                                }
                            },
                        actions =
                            if (message.status == "sent" && target.state == "active")
                                ({ actionMessage = message })
                            else null,
                        profile =
                            when {
                                human != null -> profile
                                actor == null -> null
                                group == null -> profile
                                else -> ({ memberProfile(actor.id) })
                            },
                        nudgeActor = when {
                            human != null && target.state == "active" -> ({ nudge(human.id) })
                            actionActor != null -> ({ nudge(actionActor.id) })
                            else -> null
                        },
                        mentionActor =
                            if (group != null && actionActor != null)
                                ({ mention(actionActor, group) })
                            else null,
                        retry = if (target.state == "active") ({ model.retryMessage(message.id) }) else null,
                        attachment =
                            message.links.asset?.let { asset ->
                                { ChatAttachment(message.id, asset, model, playback) { previewAsset = it } }
                            },
                    )
                }
            }
        }
        summary?.replyError?.let { error ->
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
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
            draft.reference?.let { id ->
                val source = messageIndex[id]?.let(displayed::get)
                if (source != null) {
                    Row(
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${name(source.senderId, source.senderName)}：${source.text.ifBlank { source.links.asset?.preview.orEmpty() }}",
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        IconButton(onClick = { edit(draft.copy(reference = null)) }) {
                            Icon(Icons.Outlined.Close, contentDescription = "取消引用")
                        }
                    }
                }
            }
            MessageComposer(
                busy = state.busy,
                toggleVoice = {
                    keyboard?.hide()
                    focusManager.clearFocus()
                    playback.stop()
                    mediaPanel = null
                    voiceMode = !voiceMode
                    if (!voiceMode) focusComposer = true
                },
                attach = { togglePanel(ComposerPanel.Attachments) },
                stickers = { togglePanel(ComposerPanel.Stickers) },
                panel = mediaPanel,
                edit = { mediaPanel = null },
                voice =
                    if (!voiceMode) null
                    else
                        ({
                            val maxSeconds =
                                state.chat.catalog
                                    .optJSONObject("media_limits")
                                    ?.optInt("voice_seconds", 120) ?: 120
                            ChatVoiceInput(model, state.busy, maxSeconds) { file, done ->
                                upload("voice", { file.voiceInput() }, done)
                            }
                        }),
                value = editor,
                change = { value ->
                    if (value.text.length <= MessageLimit) {
                        editor = value
                        if (value.text != draft.text) {
                            val at = value.selection.start - 1
                            if (
                                participants.isNotEmpty() &&
                                    value.selection.collapsed &&
                                    draft.startsMention(value.text, at)
                            )
                                mentionPicker = true
                            edit(draft.edit(value.text))
                        }
                    }
                },
                focus = fieldFocus,
                send = { send() },
            )
            ChatMediaPanels(
                mediaPanel,
                { mediaPanel = null },
                model,
                state.chat.stickers,
                state.busy,
                upload = { kind, source -> upload(kind, source) },
                sendSticker = { send(it) },
            )
        }
    }
    previewAsset?.let { asset -> ImagePreview(asset, model) { previewAsset = null } }
    if (mentionPicker && group != null) {
        MentionPicker(
            title = "提及成员",
            friends = participants,
            name = group::groupName,
            dismiss = { mentionPicker = false },
            select = {
                mention(it, group)
                mentionPicker = false
            },
        )
    }
    actionMessage?.let { message ->
        val nudgeTarget =
            if (message.senderKind == "role") friends[message.senderId] ?: direct else null
        ModalBottomSheet(
            onDismissRequest = { actionMessage = null },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(bottom = 12.dp)) {
                SettingRow(
                    "引用",
                    icon = Icons.Outlined.FormatQuote,
                    showChevron = false,
                    click = {
                        edit(draft.copy(reference = message.id))
                        actionMessage = null
                    },
                )
                if (nudgeTarget != null && (group == null || nudgeTarget.id in participantIds)) {
                    SettingRow(
                        "拍一拍",
                        icon = Icons.Outlined.TouchApp,
                        showChevron = false,
                        click = {
                            nudge(nudgeTarget.id)
                            actionMessage = null
                        },
                    )
                }
            }
        }
    }
}
