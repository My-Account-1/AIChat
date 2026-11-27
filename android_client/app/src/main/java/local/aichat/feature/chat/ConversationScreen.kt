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
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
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
import local.aichat.app.imageAssets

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

/** 失败文本弹窗绑定弹出时的所属成员代次，避免切权或重加后沿用新代次提交。 */
private data class FailedMessageDialog(
    val message: ChatMessage,
    val membershipId: String?,
)

/** 两个拍一拍入口与执行前复核共用同一当前目标判定。 */
private fun nudgeTargetId(
    state: AppState,
    target: ConversationTarget,
    senderId: String,
): String? {
    val accountId = state.profile?.id ?: return null
    if (senderId.isBlank() || senderId == accountId) return null
    val access = state.chat.historyAccess[target.id] ?: return null
    if (!access.canSend) return null
    return when (target) {
        is ConversationTarget.Human -> {
            val current = state.chat.contacts.firstOrNull { it.conversationId == target.id } ?: return null
            if (current.state == "active" && current.visible && current.id == senderId) current.id else null
        }
        is ConversationTarget.Direct -> {
            val current = state.chat.friends.firstOrNull { it.conversationId == target.id } ?: return null
            if (current.state == "active" && current.id == senderId) current.id else null
        }
        is ConversationTarget.Group -> {
            val current = state.chat.groups.firstOrNull { it.id == target.id } ?: return null
            val inRoster = current.state == "active" &&
                current.members.any { it.active && it.roleId == senderId } &&
                state.chat.friends.any { it.id == senderId }
            if (inRoster) senderId else null
        }
        is ConversationTarget.Shared -> {
            val current = state.chat.sharedGroups.firstOrNull { it.id == target.id } ?: return null
            if (current.active && current.members.any { it.id == senderId }) senderId else null
        }
    }
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationPage(
    state: AppState,
    target: ConversationTarget,
    model: AppViewModel,
    origin: ActionOrigin,
    attachmentOwner: ChatAttachmentOwner,
    voiceSubmission: VoiceSubmission,
    back: () -> Unit,
    profile: () -> Unit,
    search: (() -> Unit)? = null,
    highlightedMessageId: String? = null,
    memberProfile: (String, String, Boolean) -> Unit = { _, _, _ -> },
    paging: ChatPaging,
) {
    val entryKey = origin.entryKey
    val conversationId = target.id
    val group = (target as? ConversationTarget.Group)?.group
    val direct = (target as? ConversationTarget.Direct)?.friend
    val human = (target as? ConversationTarget.Human)?.contact
    val shared = (target as? ConversationTarget.Shared)?.group
    val access = state.chat.historyAccess.getValue(conversationId)
    val membershipId = access.generation
    val friends = remember(state.chat.friends) { state.chat.friends.associateBy { it.id } }
    val people = remember(shared) { shared?.members.orEmpty().associateBy { it.id } }
    val contacts = remember(state.chat.contacts) { state.chat.contacts.associateBy { it.id } }
    val accountId = state.profile?.id
    val roster = remember(group, shared, state.chat.friends, state.chat.contacts, accountId) {
        group?.mentionOptions(state.chat) ?: shared?.mentionOptions(state.chat, accountId).orEmpty()
    }
    val mentionOptions = remember(roster, accountId) { roster.filter { it.id != accountId } }
    val senderIdentities = remember(roster, state.chat.friends, state.chat.contacts) {
        roster.map { it.copy(name = state.chat.displayName(it.id, it.name)) }.distinctIdentities()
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
    var voiceMode by remember(conversationId) { mutableStateOf(false) }
    var mediaPanel by remember(conversationId) { mutableStateOf<ComposerPanel?>(null) }
    var previewAsset by remember(conversationId) { mutableStateOf<MediaAsset?>(null) }
    val playback = rememberVoicePlayback()
    val scope = rememberCoroutineScope()
    val fieldFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val draft = state.chat.drafts[conversationId] ?: ChatDraft()
    val draftAccount = checkNotNull(state.accountScope)
    var mentionPicker by remember(draftAccount, conversationId, membershipId) { mutableStateOf(false) }
    var focusComposer by remember(draftAccount, conversationId, membershipId) { mutableStateOf(false) }
    var failedMessage by remember(draftAccount, conversationId, membershipId) {
        mutableStateOf<FailedMessageDialog?>(null)
    }
    var actionMessage by remember(draftAccount, conversationId, membershipId) {
        mutableStateOf<ChatMessage?>(null)
    }
    LaunchedEffect(draftAccount, conversationId, membershipId, access.canSend) {
        if (!access.canSend) {
            actionMessage = null
            failedMessage = null
            mentionPicker = false
            focusComposer = false
        }
    }
    val recovery = state.draftRecovery(conversationId)
    val editor = remember(draftAccount, conversationId, recovery.revision) {
        DraftEditor(draft, model.draftSelection(conversationId, draft.text))
    }
    var seenRecovery by remember(draftAccount, conversationId) { mutableLongStateOf(recovery.revision) }
    SideEffect { editor.maxLength = state.chat.messageTextLimit }
    fun persist(): Boolean =
        model.persistDraft(draftAccount, conversationId, recovery.revision, editor.current(), editor.field.selection)
    fun acceptsDraftEdits() = model.acceptsDraftEdits(draftAccount, conversationId, recovery.revision)

    fun editLink(value: ChatDraft) {
        if (!acceptsDraftEdits()) return
        editor.replace(value, editor.field.selection.end)
        persist()
    }

    val canMention by rememberUpdatedState(mentionOptions.isNotEmpty() && access.canSend)
    LaunchedEffect(editor) {
        snapshotFlow { Triple(editor.field.text.toString(), editor.field.selection, editor.metadataRevision) }.collect {
            val mention = editor.synchronize()
            if (persist() && canMention && mention) mentionPicker = true
        }
    }
    LaunchedEffect(editor, draft) {
        if (acceptsDraftEdits() && editor.current().isEmpty && !draft.isEmpty && model.chatDraft(conversationId) == draft) {
            editor.replace(draft, model.draftSelection(conversationId, draft.text).end, reset = true)
        }
    }
    LaunchedEffect(recovery.revision) {
        if (seenRecovery != recovery.revision && recovery.restored && access.canSend && acceptsDraftEdits()) {
            voiceMode = false
            mediaPanel = null
            focusComposer = true
        }
        seenRecovery = recovery.revision
    }
    DisposableEffect(editor) {
        onDispose { persist() }
    }

    fun mention(person: MentionOption) {
        if (!acceptsDraftEdits()) return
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

    fun nudge(senderId: String) {
        if (!model.isCurrentAccount(draftAccount)) return
        val latest = model.state.value
        if (latest.accountScope !== draftAccount) return
        val latestAccess = latest.chat.historyAccess[conversationId] ?: return
        if (!latestAccess.canSend || latestAccess.generation != membershipId) return
        val targetId = nudgeTargetId(latest, target, senderId) ?: return
        model.send(
            account = draftAccount,
            conversationId = conversationId,
            text = "",
            links = MessageLinks(nudge = targetId),
            membershipId = latestAccess.generation,
        )
    }

    LaunchedEffect(focusComposer, mentionPicker, access.canSend) {
        if (focusComposer && !mentionPicker && access.canSend && !voiceMode) {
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
    // 历史窗口与发件箱异步更新，已落库消息优先展示并从待发列表剔除，保证 LazyColumn key 唯一。
    val confirmedIds = remember(messages, deliveries) {
        buildSet(messages.size + deliveries.size) {
            messages.forEach { add(it.id) }
            deliveries.forEach { add(it.id) }
        }
    }
    val queued =
        remember(state.chat.outbox, conversationId, access, confirmedIds) {
            if (!access.canSend) emptyList()
            else state.chat.outbox.filter { it.conversationId == conversationId && it.id !in confirmedIds }
        }
    val echoes = if (paging.atLatestWindow) deliveries else emptyList()
    val outbox = if (paging.atLatestWindow) queued else emptyList()
    val displayed = remember(messages, echoes, outbox) {
        (messages + echoes + outbox).distinctBy(ChatMessage::id).asReversed()
    }
    val messageIndex =
        remember(displayed) {
            displayed.mapIndexed { index, message -> message.id to index }.toMap()
        }
    val position = paging.position
    val initialIndex = messageIndex[position?.id] ?: -1
    val list = remember(conversationId) { LazyListState() }
    val pendingAnchor = position != null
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
    LaunchedEffect(nearOlder, messages.firstOrNull()?.seq, paging.older, paging.loading, paging.error, pendingAnchor) {
        if (!pendingAnchor && nearOlder && paging.older && !paging.loading && paging.error == null)
            paging.loadOlder()
    }
    val summary = state.chat.conversations.firstOrNull { it.id == conversationId }
    val latestMessage = messages.lastOrNull()
    val latest = latestMessage?.seq ?: 0L
    val following = paging.atLatestWindow && !pendingAnchor && bottomVisible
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
        if (consumeDraft && !persist()) return
        val value = if (consumeDraft) model.chatDraft(conversationId) else ChatDraft()
        val links =
            MessageLinks(
                mentioned = value.mentions.map { it.roleId }.toSet() intersect participantIds,
                reference = value.reference,
                asset = asset,
                referencePreview = value.referencePreview,
            )
        val followAfterSend = latestPaging.position == null
        val accepted = model.send(
            account = draftAccount,
            conversationId = conversationId,
            text = value.text,
            links = links,
            membershipId = membershipId,
            originalDraft = value.takeIf { consumeDraft },
            enqueued = { saved ->
                if (saved && followAfterSend && latestPaging.followSent()) {
                    followSentMessage = true
                }
            },
        )
        if (accepted && consumeDraft) editor.replace(ChatDraft(), reset = true)
    }
    val followAttachment = remember(conversationId) {
        {
            if (latestPaging.followSent()) followSentMessage = true
        }
    }
    DisposableEffect(attachmentOwner, entryKey, followAttachment) {
        attachmentOwner.bindFollow(entryKey, followAttachment)
        onDispose { attachmentOwner.unbindFollow(entryKey, followAttachment) }
    }
    fun upload(kind: String, source: () -> MediaInput, settled: (Boolean) -> Unit = {}) {
        val followAfterSend = latestPaging.position == null
        model.queueMedia(
            account = draftAccount,
            conversationId = conversationId,
            membershipId = membershipId,
            kind = kind,
            source = source,
            settled = { saved ->
                settled(saved)
                if (saved && followAfterSend && latestPaging.followSent()) {
                    followSentMessage = true
                }
            },
        )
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
    BackHandler(enabled = mediaPanel != null && access.canSend) { mediaPanel = null }
    val currentInitialIndex by rememberUpdatedState(initialIndex)
    LaunchedEffect(position, initialIndex >= 0) {
        if (position != null && currentInitialIndex >= 0) {
            list.scrollToItem(currentInitialIndex, position.offset)
            latestPaging.positioned(position)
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
                !pendingAnchor &&
                (ownSend || bottomVisible || wasFollowing)
        ) {
            list.scrollToItem(0)
            if (ownSend) followSentMessage = false
        }
        latestId = next
    }
    LaunchedEffect(latestMessage?.id, bottomVisible, pendingAnchor, summary?.readSeq, state.connected, paging.canReadToTail) {
        if (state.connected && paging.canReadToTail && bottomVisible && !pendingAnchor &&
            latestMessage != null && latest > (summary?.readSeq ?: 0)
        ) paging.markRead(latestMessage)
    }
    Header(
        title = target.title,
        back = back,
        subtitle =
            if (conversationId in state.connection.typing && access.canSend) "对方正在输入…" else null,
        wideActions = search != null && group == null && shared == null,
        titleEnd = {
            if (group != null) {
                Text("(${roster.size + 1})", style = MaterialTheme.typography.titleMedium)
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
                val resumeTarget = when {
                    group != null -> ActionTarget.Group(group.id)
                    direct != null -> ActionTarget.Role(direct.id)
                    human?.stoppedByMe == true -> ActionTarget.Contact(human.id)
                    else -> null
                }
                if (target.state == "inactive" && resumeTarget != null) {
                    TextButton(
                        onClick = {
                            when {
                                group != null -> model.groupActive(origin = origin, id = group.id, active = true)
                                direct != null -> model.contact(origin = origin, roleId = direct.id, active = true)
                                human != null -> model.changeContact(origin = origin, contact = human, change = ContactChange.Resume)
                            }
                        },
                        enabled = !state.isBusy(resumeTarget),
                    ) {
                        Text("取消停用")
                    }
                }
            }
        }
        if (paging.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        paging.error?.let {
            SettingRow(it, value = if (paging.retry != null) "重试" else "", click = paging.retry)
        }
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
                    val nudgeTarget = nudgeTargetId(state, target, message.senderId)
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
                        sender = senderIdentities[message.senderId]?.let { "$sender · $it" } ?: sender,
                        showSender = group != null || shared != null,
                        message = message,
                        connected = state.connected,
                        nudgeName =
                            message.links.nudge?.let { name(it, message.text.removePrefix("拍了拍")) },
                        reference = preview?.let(::quoteText),
                        onReference = message.links.reference?.let { id -> ({ locateReference(id) }) },
                        actions =
                            if (message.status == "sent" && access.canSend)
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
                        nudgeActor = nudgeTarget?.let { id -> ({ nudge(id) }) },
                        mentionActor = if (access.canSend && mentionTarget != null)
                            ({ mention(mentionTarget) }) else null,
                        retry = if (access.canSend) ({
                            if (message.originalDraft == null) {
                                model.retryMessage(
                                    account = draftAccount,
                                    conversationId = conversationId,
                                    id = message.id,
                                    membershipId = membershipId,
                                )
                            } else {
                                failedMessage = FailedMessageDialog(
                                    message = message,
                                    membershipId = membershipId,
                                )
                            }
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
                TextButton(onClick = paging.returnToLatest, enabled = paging.canOpenLatest && !paging.loading) {
                    Text(delivery)
                }
            }
        }
        if (paging.newer || pendingAnchor || offerRead) Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            if (paging.newer) {
                TextButton(enabled = paging.canLoadNewer && !paging.loading, onClick = paging.loadNewer) {
                    Text(if (state.connected) "较新记录" else "较新缓存")
                }
            }
            if (paging.newer || pendingAnchor) {
                TextButton(enabled = paging.canOpenLatest && !paging.loading, onClick = paging.returnToLatest) {
                    Text("回到最新")
                }
            } else {
                TextButton(onClick = { latestMessage?.let(paging.markRead) }) {
                    val unread = summary?.unread ?: 0
                    Text(
                        if (unread > 0) "标记 ${unread} 条为已读" else "标为已读",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        ReplyStatus(
            summary?.replyFailures.orEmpty(),
            state.isBusy(ActionTarget.Reply(conversationId)) || !access.canSend,
            ::name,
        ) { role, failure ->
            model.retryReply(origin = origin, conversationId = conversationId, roleId = role, failureId = failure)
        }
        if (access.canSend) {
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
                busy = state.connectionBusy || recovery.pending,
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
                            ChatVoiceInput(
                                model = model,
                                submission = voiceSubmission,
                                busy = state.connectionBusy,
                                maxSeconds = maxSeconds,
                            ) { file, done ->
                                upload("voice", { file.voiceInput() }, done)
                            }
                        }),
                value = editor,
                focus = fieldFocus,
                send = { send() },
            )
            ChatMediaPanels(
                panel = mediaPanel,
                close = { mediaPanel = null },
                model = model,
                personal = state.chat.stickers,
                busy = state.connectionBusy,
                importingSticker = state.isBusy(ActionTarget.Stickers),
                onPickImage = {
                    if (model.isCurrentAccount(draftAccount)) {
                        attachmentOwner.pickImage(
                            account = draftAccount,
                            identityKey = state.identityKey,
                            entryKey = entryKey,
                            conversationId = conversationId,
                            membershipId = membershipId,
                            followAfterSend = latestPaging.position == null,
                        )
                    }
                },
                onTakePhoto = {
                    if (model.isCurrentAccount(draftAccount)) {
                        attachmentOwner.takePhoto(
                            account = draftAccount,
                            identityKey = state.identityKey,
                            entryKey = entryKey,
                            conversationId = conversationId,
                            membershipId = membershipId,
                            followAfterSend = latestPaging.position == null,
                        )
                    }
                },
                onPickFile = {
                    if (model.isCurrentAccount(draftAccount)) {
                        attachmentOwner.pickFile(
                            account = draftAccount,
                            identityKey = state.identityKey,
                            entryKey = entryKey,
                            conversationId = conversationId,
                            membershipId = membershipId,
                            followAfterSend = latestPaging.position == null,
                        )
                    }
                },
                onImportSticker = {
                    if (model.isCurrentAccount(draftAccount) && !state.isBusy(ActionTarget.Stickers)) {
                        attachmentOwner.importSticker(
                            account = draftAccount,
                            identityKey = state.identityKey,
                        )
                    }
                },
                sendSticker = { send(it) },
            )
        }
    }
    previewAsset?.let { asset ->
        val photos = displayed.asReversed().mapNotNull { it.links.asset?.takeIf { image -> image.kind == "image" } }
        val initial = remember(asset.id) {
            (if (asset.kind == "image") photos + asset else listOf(asset)).distinctBy { it.id }
        }
        val live = photos.associateBy(MediaAsset::id)
        val gallery = initial.map { live[it.id] ?: it }
        ImagePreview(asset = live[asset.id] ?: asset, images = model.imageAssets(), gallery = gallery) { previewAsset = null }
    }
    if (mentionPicker && access.canSend) {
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
    if (access.canSend) failedMessage?.let { dialog ->
        FailedTextActions(
            hasDraft = !editor.current().isEmpty,
            dismiss = { failedMessage = null },
            retry = {
                failedMessage = null
                model.retryMessage(
                    account = draftAccount,
                    conversationId = conversationId,
                    id = dialog.message.id,
                    membershipId = dialog.membershipId,
                )
            },
            restore = {
                failedMessage = null
                model.restoreMessageDraft(
                    account = draftAccount,
                    revision = recovery.revision,
                    message = dialog.message,
                    value = editor.current(),
                    selection = editor.field.selection,
                    membershipId = dialog.membershipId,
                )
            },
        )
    }
    if (access.canSend) actionMessage?.let { message ->
        val nudgeTarget = nudgeTargetId(state, target, message.senderId)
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
                        val latest = model.state.value
                        val latestAccess = latest.chat.historyAccess[conversationId]
                        if (
                            model.isCurrentAccount(draftAccount) &&
                            latest.accountScope === draftAccount &&
                            latestAccess != null &&
                            latestAccess.canSend &&
                            latestAccess.generation == membershipId
                        ) {
                            editLink(editor.current().copy(reference = message.id, referencePreview = ReferencePreview.from(message)))
                            voiceMode = false
                            mediaPanel = null
                            focusComposer = true
                        }
                        actionMessage = null
                    },
                )
                if (nudgeTarget != null) {
                    SettingRow(
                        "拍一拍",
                        icon = Icons.Outlined.TouchApp,
                        showChevron = false,
                        click = {
                            nudge(nudgeTarget)
                            actionMessage = null
                        },
                    )
                }
            }
        }
    }
}
