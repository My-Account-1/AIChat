package local.aichat.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ChatDraft
import local.aichat.data.ChatMessage
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.MediaAsset
import local.aichat.data.MediaInput
import local.aichat.data.HumanContact
import local.aichat.data.SharedGroup
import local.aichat.data.ReferencePreview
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

    data class Shared(val group: SharedGroup) : ConversationTarget {
        override val id get() = group.id
        override val title get() = group.title
        override val state get() = if (group.active) "active" else "archived"
    }
}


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
    initialScrollOffset: Int = 0,
    highlightedMessageId: String? = null,
    memberProfile: (String, String, Boolean) -> Unit = { _, _, _ -> },
    paging: ChatPaging,
) {
    val conversationId = target.id
    val group = (target as? ConversationTarget.Group)?.group
    val direct = (target as? ConversationTarget.Direct)?.friend
    val human = (target as? ConversationTarget.Human)?.contact
    val shared = (target as? ConversationTarget.Shared)?.group
    val access = state.chat.historyAccess.getValue(conversationId)
    val membershipId = access.generation
    val friends = remember(state.chat.friends) { state.chat.friends.associateBy { it.id } }
    val participants =
        remember(group, friends) {
            group?.members.orEmpty().filter { it.active }.mapNotNull { friends[it.roleId] }
        }
    val people = remember(shared) { shared?.members.orEmpty().associateBy { it.id } }
    val contacts = remember(state.chat.contacts) { state.chat.contacts.associateBy { it.id } }
    val accountId = state.profile?.id
    val mentionOptions = remember(group, participants, shared, contacts, friends, accountId) {
        if (group != null) participants.map {
            MentionOption(
                id = it.id, name = group.groupName(it), avatar = it.avatar,
                aliases = listOf(it.nickname, it.remark),
                detail = "AI 角色",
                identity = it.remark.ifBlank { it.nickname.takeIf { name -> name != group.groupName(it) }.orEmpty() },
            )
        } else shared?.orderedMembers(accountId).orEmpty().filter { it.id != accountId }.map {
            MentionOption(
                id = it.id, name = it.displayName, avatar = null,
                aliases = listOf(it.person.nickname, contacts[it.id]?.remark.orEmpty(), friends[it.id]?.remark.orEmpty()),
                detail = if (it.isRole) "AI 角色" else null,
                avatarId = it.avatarId,
                identity = it.person.username.takeIf { name -> name.isNotBlank() }
                    ?: friends[it.id]?.remark?.takeIf(String::isNotBlank)
                    ?: it.creatorId?.let { creator -> people[creator]?.displayName }?.takeIf(String::isNotBlank)
                    ?: it.person.nickname.takeIf { original -> original != it.displayName },
            )
        }
    }
    val participantIds = remember(mentionOptions) { mentionOptions.mapTo(hashSetOf()) { it.id } }
    fun name(id: String, fallback: String): String {
        val account = state.profile
        if (account != null && id == account.id)
            return people[id]?.displayName ?: group?.userNickname.orEmpty().ifBlank { account.nickname }
        if (shared != null) {
            val display = people[id]?.displayName ?: fallback
            return state.chat.displayName(id, display)
        }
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
    var failedMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var restoringDraft by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val fieldFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val draft = state.chat.drafts[conversationId] ?: ChatDraft()
    val editor = remember(state.identityKey, conversationId) {
        DraftEditor(draft, model.draftSelection(conversationId, draft.text))
    }
    var submittedDraft by remember(editor) { mutableStateOf<ChatDraft?>(null) }
    SideEffect { editor.maxLength = state.chat.messageTextLimit }
    fun persist() {
        val current = editor.current()
        if (current == submittedDraft && model.chatDraft(conversationId).isEmpty) return
        model.persistDraft(state.identityKey, conversationId, current, editor.field.selection)
    }
    fun editLink(value: ChatDraft) {
        if (restoringDraft) return
        editor.replace(value, editor.field.selection.end)
        persist()
    }

    val canMention by rememberUpdatedState(mentionOptions.isNotEmpty())
    LaunchedEffect(editor) {
        snapshotFlow { editor.field.text.toString() to editor.field.selection }.collect {
            val mention = editor.synchronize()
            persist()
            if (canMention && mention) mentionPicker = true
        }
    }
    DisposableEffect(editor) {
        onDispose { persist() }
    }

    fun mention(person: MentionOption) {
        if (restoringDraft) return
        voiceMode = false
        mediaPanel = null
        val current = editor.current()
        val updated =
            current.mention(
                roleId = person.id,
                name = person.name,
                start = editor.field.selection.min,
                end = editor.field.selection.max,
                maxLength = state.chat.messageTextLimit,
            )
        if (updated != current) {
            editor.replace(updated, updated.mentions.last().end + 1)
            persist()
            focusComposer = true
        }
    }

    fun nudge(roleId: String) {
        model.send(conversationId, "", MessageLinks(nudge = roleId), membershipId = membershipId)
    }

    LaunchedEffect(focusComposer, mentionPicker, target.state) {
        if (focusComposer && !mentionPicker && target.state == "active" && !voiceMode) {
            fieldFocus.requestFocus()
            keyboard?.show()
            focusComposer = false
        }
    }
    val messages = paging.messages
    val recent = state.chat.messagesByConversation[conversationId].orEmpty()
    val deliveredIds = state.chat.recentDeliveries[conversationId].orEmpty()
    val deliveries = remember(messages, recent, deliveredIds, access) {
        if (!access.canSend || deliveredIds.isEmpty()) emptyList()
        else {
            val tail = messages.lastOrNull()?.seq ?: 0
            recent.filter { it.id in deliveredIds && it.seq > tail && access.allows(it.seq) }
        }
    }
    val queued =
        remember(state.chat.outbox, conversationId, access) {
            if (!access.canSend) emptyList()
            else state.chat.outbox.filter { it.conversationId == conversationId }
        }
    val echoes = if (paging.atLatestWindow) deliveries else emptyList()
    val outbox = if (paging.atLatestWindow) queued else emptyList()
    val displayed = remember(messages, echoes, outbox) { (messages + echoes + outbox).asReversed() }
    val messageIndex =
        remember(displayed) {
            displayed.mapIndexed { index, message -> message.id to index }.toMap()
        }
    val initialIndex = messageIndex[initialMessageId] ?: -1
    val list = remember(conversationId) { LazyListState() }
    var pendingAnchor by remember(conversationId, initialMessageId) {
        mutableStateOf(initialMessageId != null)
    }
    var latestId by remember { mutableStateOf(displayed.firstOrNull()?.id) }
    var followSentMessage by remember(conversationId) { mutableStateOf(false) }
    val bottomVisible by remember {
        derivedStateOf { !list.canScrollBackward && list.layoutInfo.visibleItemsInfo.isNotEmpty() }
    }
    val nearOlder by remember(displayed.size) {
        derivedStateOf {
            displayed.isNotEmpty() && list.layoutInfo.visibleItemsInfo.any { it.index >= displayed.lastIndex - 2 }
        }
    }
    LaunchedEffect(nearOlder, messages.firstOrNull()?.seq, paging.older, paging.loading, paging.error) {
        if (nearOlder && paging.older && !paging.loading && paging.error == null)
            paging.loadOlder()
    }
    val summary = state.chat.conversations.firstOrNull { it.id == conversationId }
    val latest = messages.lastOrNull()?.seq ?: 0L
    val following = paging.canReadToTail && !pendingAnchor && bottomVisible
    SideEffect { model.followConversation(conversationId, following) }
    DisposableEffect(conversationId) {
        onDispose { model.followConversation(conversationId, false) }
    }
    fun quoteText(preview: ReferencePreview) = "${name(preview.senderId, preview.senderName)}：${preview.text}"
    fun locateReference(id: String) {
        val position = messageIndex[id]
        if (position != null) scope.launch { list.scrollToItem(position) }
        else paging.locate(id)
    }
    val latestPaging by rememberUpdatedState(paging)
    val publishedIds by rememberUpdatedState(remember(paging.messages) {
        paging.messages.mapTo(hashSetOf(), ChatMessage::id)
    })
    fun send(asset: MediaAsset? = null) {
        val consumeDraft = asset == null
        if (consumeDraft && submitting) return
        val draftSnapshot = editor.current()
        if (consumeDraft) persist()
        val value = if (consumeDraft) model.chatDraft(conversationId) else ChatDraft()
        val links =
            MessageLinks(
                mentioned = value.mentions.map { it.roleId }.toSet() intersect participantIds,
                reference = value.reference,
                asset = asset,
                referencePreview = value.referencePreview,
            )
        if (consumeDraft) {
            submitting = true
            submittedDraft = draftSnapshot
        }
        model.send(
            conversationId, value.text, links,
            consumeDraft = consumeDraft, membershipId = membershipId,
            originalDraft = value.takeIf { consumeDraft },
            enqueued = { saved ->
                if (consumeDraft) submitting = false
                if (saved) {
                    if (consumeDraft && editor.current() == draftSnapshot &&
                        model.chatDraft(conversationId).isEmpty
                    ) editor.replace(ChatDraft(), reset = true)
                    followSentMessage = true
                    latestPaging.takeIf { it.newer }?.latest?.invoke()
                }
            },
        )
    }
    fun upload(kind: String, source: () -> MediaInput, settled: (Boolean) -> Unit = {}) {
        model.queueMedia(conversationId, membershipId, kind, source) { saved ->
            settled(saved)
            if (saved) {
                followSentMessage = true
                latestPaging.takeIf { it.newer }?.latest?.invoke()
            }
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
    LaunchedEffect(initialIndex, paging.anchorSettled) {
        if (pendingAnchor && initialIndex >= 0) {
            list.scrollToItem(initialIndex, initialScrollOffset)
            pendingAnchor = false
        } else if (paging.anchorSettled) {
            pendingAnchor = false
        }
    }
    LaunchedEffect(list, pendingAnchor) {
        if (!pendingAnchor) snapshotFlow {
            val atLatest = !latestPaging.newer && !list.canScrollBackward
            val position = list.layoutInfo.visibleItemsInfo.filter { it.key in publishedIds }
                .minByOrNull { kotlin.math.abs(it.index - list.firstVisibleItemIndex) }
            when {
                atLatest -> null to 0
                position == null -> null
                position.index == list.firstVisibleItemIndex -> position.key as String to list.firstVisibleItemScrollOffset
                else -> position.key as String to 0
            }
        }.collect { position ->
            if (position != null) latestPaging.capturePosition(position.first, position.second)
        }
    }
    var highlight by remember(highlightedMessageId) { mutableStateOf(highlightedMessageId) }
    LaunchedEffect(highlightedMessageId, pendingAnchor) {
        if (highlightedMessageId != null && !pendingAnchor) {
            delay(1700)
            highlight = null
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
    LaunchedEffect(latest, bottomVisible, pendingAnchor, summary?.readSeq, state.connected, paging.canReadToTail) {
        if (state.connected && paging.canReadToTail && bottomVisible && !pendingAnchor && latest > (summary?.readSeq ?: 0))
            model.markRead(conversationId, latest)
    }
    Header(
        title = target.title,
        back = back,
        subtitle =
            if (conversationId in state.typing && target.state == "active") "对方正在输入…" else null,
        wideActions = search != null && group == null && shared == null,
        titleEnd = {
            if (group != null) {
                Text("(${participants.size + 1})", style = MaterialTheme.typography.titleMedium)
            }
            if (shared != null && shared.active) Text("(${people.size})", style = MaterialTheme.typography.titleMedium)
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
            if (search != null && group == null && shared == null) {
                IconButton(onClick = search) {
                    Icon(Icons.Outlined.Search, contentDescription = "查找聊天记录")
                }
            }
            IconButton(onClick = profile) {
                Icon(
                    Icons.Outlined.MoreHoriz,
                    contentDescription = if (group == null && shared == null) "好友资料" else "群聊信息",
                )
            }
        },
    )
    HorizontalDivider(thickness = 0.5.dp)
    Column(Modifier.fillMaxSize().imePadding()) {
        if (target.state in listOf("inactive", "removed", "archived")) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    .background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when {
                        target.state == "removed" -> "你们已不是好友"
                        shared?.state == "dissolved" -> "群聊已解散"
                        shared?.state == "removed" -> "你已被移出群聊"
                        shared?.state == "left" -> "你已退出群聊"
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
        if (paging.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        paging.error?.let { SettingRow(it, value = "重试", click = paging.retry) }
        val offerRead = state.connected && !paging.newer && !paging.canReadToTail &&
            (summary?.unread ?: 0) > 0 && latest > (summary?.readSeq ?: 0) && bottomVisible && !pendingAnchor
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            reverseLayout = true,
            verticalArrangement = Arrangement.Top,
            state = list,
            contentPadding = PaddingValues(top = 8.dp, bottom = 14.dp),
        ) {
            itemsIndexed(displayed, key = { _, message -> message.id }) { index, message ->
                val older = displayed.getOrNull(index + 1)
                Column(Modifier.then(if (highlight == message.id)
                    Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier)) {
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
                    val person = people[message.senderId]
                    val mentionTarget = mentionOptions.firstOrNull { it.id == message.senderId }
                    val reference = messageIndex[message.links.reference]
                    val preview = reference?.let { ReferencePreview.from(displayed[it]) } ?: message.links.referencePreview
                    val groupAvatar = if (shared != null && person != null && message.senderId != accountId)
                        sharedAvatarData(shared.id, person.avatarId, state.connected, model) else null
                    MessageRow(
                        owner = state.profile,
                        senderAvatar = human?.peer?.avatar ?: groupAvatar ?: contacts[message.senderId]?.peer?.avatar ?: actor?.avatar,
                        sender = sender,
                        showSender = group != null || shared != null,
                        message = message,
                        nudgeName =
                            message.links.nudge?.let { name(it, message.text.removePrefix("拍了拍")) },
                        reference = preview?.let(::quoteText),
                        onReference = message.links.reference?.let { id -> ({ locateReference(id) }) },
                        actions =
                            if (message.status == "sent" && target.state == "active")
                                ({ actionMessage = message })
                            else null,
                        profile =
                            when {
                                human != null -> profile
                                shared != null ->
                                    ({ memberProfile(message.senderId, sender, message.senderKind == "role") })
                                actor == null -> null
                                group == null -> profile
                                else -> ({ memberProfile(actor.id, sender, true) })
                            },
                        nudgeActor = when {
                            human != null && target.state == "active" -> ({ nudge(human.id) })
                            shared?.active == true && mentionTarget != null -> ({ nudge(mentionTarget.id) })
                            shared == null && actionActor != null -> ({ nudge(actionActor.id) })
                            else -> null
                        },
                        mentionActor = if (target.state == "active" && mentionTarget != null)
                            ({ mention(mentionTarget) }) else null,
                        retry = if (target.state == "active") ({
                            if (message.originalDraft == null) model.retryMessage(message.id, membershipId)
                            else failedMessage = message
                        }) else null,
                        attachment =
                            message.links.asset?.let { asset ->
                                { ChatAttachment(message.id, asset, model, playback) { previewAsset = it } }
                            },
                    )
                }
            }
            if (paging.older) item {
                TextButton(onClick = paging.loadOlder, enabled = !paging.loading) { Text("加载更早消息") }
            }
        }
        if (!paging.atLatestWindow) {
            val failed = queued.count { it.status == "failed" }
            val pending = queued.size - failed
            val delivery = listOfNotNull(
                "${pending} 条待发送".takeIf { pending > 0 },
                "${failed} 条发送失败".takeIf { failed > 0 },
                "${deliveries.size} 条已送达".takeIf { deliveries.isNotEmpty() },
            ).joinToString(" · ")
            if (delivery.isNotEmpty()) {
                TextButton(onClick = paging.latest, enabled = paging.canOpenLatest && !paging.loading) {
                    Text(delivery)
                }
            }
        }
        if (paging.newer || offerRead) Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            if (paging.newer) {
                TextButton(enabled = paging.canLoadNewer && !paging.loading, onClick = paging.loadNewer) {
                    Text("较新记录")
                }
                TextButton(enabled = paging.canOpenLatest && !paging.loading, onClick = paging.latest) {
                    Text("回到最新")
                }
            } else {
                TextButton(onClick = { model.markRead(conversationId, latest) }) {
                    Text("标为已读", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        ReplyStatus(summary?.replyFailures.orEmpty(), state.busy || target.state != "active", ::name) { role, failure ->
            model.retryReply(conversationId, role, failure)
        }
        if (target.state == "active") {
            draft.reference?.let { id ->
                val preview = messageIndex[id]?.let { ReferencePreview.from(displayed[it]) } ?: draft.referencePreview
                if (preview != null) {
                    Row(
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            quoteText(preview),
                            Modifier.weight(1f).clickable { locateReference(id) },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        IconButton(onClick = { editLink(editor.current().copy(reference = null, referencePreview = null)) }) {
                            Icon(Icons.Outlined.Close, contentDescription = "取消引用")
                        }
                    }
                }
            }
            MessageComposer(
                busy = state.busy || restoringDraft,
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
                focus = fieldFocus,
                send = { send() },
            )
            ChatMediaPanels(
                mediaPanel,
                { mediaPanel = null },
                model,
                state.chat.stickers,
                state.busy,
                upload = { kind, source, settled -> upload(kind, source, settled) },
                sendSticker = { send(it) },
            )
        }
    }
    previewAsset?.let { asset -> ImagePreview(asset, model) { previewAsset = null } }
    if (mentionPicker && target.state == "active") {
        MentionPicker(
            title = "提及成员",
            options = mentionOptions,
            dismiss = { mentionPicker = false },
            select = {
                mention(it)
                mentionPicker = false
            },
            avatarData = { person ->
                if (shared != null) sharedAvatarData(shared.id, person.avatarId, state.connected, model)
                else person.avatar
            },
        )
    }
    failedMessage?.let { message ->
        FailedTextActions(
            hasDraft = !draft.isEmpty,
            dismiss = { failedMessage = null },
            retry = {
                failedMessage = null
                model.retryMessage(message.id, membershipId)
            },
            restore = {
                failedMessage = null
                restoringDraft = true
                model.restoreMessageDraft(message) { restored ->
                    restoringDraft = false
                    if (restored != null) {
                        editor.replace(restored, reset = true)
                        voiceMode = false
                        mediaPanel = null
                        focusComposer = true
                    }
                }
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
                        editLink(editor.current().copy(reference = message.id, referencePreview = ReferencePreview.from(message)))
                        voiceMode = false
                        mediaPanel = null
                        focusComposer = true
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
