package local.aichat.feature

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.text.BreakIterator
import java.text.Normalizer
import android.icu.lang.UCharacter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ChatData
import local.aichat.data.ChatMessage
import local.aichat.data.Friend
import local.aichat.data.GroupInfo
import local.aichat.data.HumanContact
import local.aichat.ui.Avatar
import local.aichat.ui.GroupAvatar
import local.aichat.ui.SettingRow
import local.aichat.ui.SharedGroupAvatar
import local.aichat.ui.messageTime

/** 搜索和定位共用当前账号的会话投影。 */
private class SearchIndex(chat: ChatData) {
    val friends = chat.friends.filter { it.state != "revoked" }
    val friendsById = friends.associateBy(Friend::id)
    val privateChats = friends.associateBy(Friend::conversationId)
    val humanChats = chat.contacts.filter { it.visible }.associateBy(HumanContact::conversationId)
    val peopleById = chat.contacts.filter { it.visible }.associateBy(HumanContact::id)
    val groups = chat.groups.filter { it.state != "dissolved" }.associateBy(GroupInfo::id)
    val sharedGroups = chat.sharedGroups.associateBy { it.id }
    val messagesByConversation = chat.messagesByConversation
    val historyScopes =
        groups.mapValues { (_, group) -> group.state } +
            privateChats.mapValues { (_, friend) -> friend.state } +
            humanChats.mapNotNull { (id, person) -> id?.let { it to "${person.friendshipId}:${person.state}" } }.toMap() +
            sharedGroups.mapValues { (_, group) -> "${group.membershipId}:${group.cutoff}" }

    fun title(id: String) = groups[id]?.title ?: sharedGroups[id]?.title ?: privateChats[id]?.displayName ?: humanChats[id]?.displayName
    fun allowed(message: ChatMessage) =
        title(message.conversationId) != null && sharedGroups[message.conversationId]?.allows(message.seq) != false

    fun sender(message: ChatMessage): String {
        val contact = peopleById[message.senderId]
        val role = friendsById[message.senderId]
        val member = sharedGroups[message.conversationId]?.members?.firstOrNull { it.id == message.senderId }
        return contact?.remark.orEmpty().ifBlank { role?.remark.orEmpty() }
            .ifBlank { member?.displayName ?: message.senderName }
    }
}

private fun String.searchFold(): String = UCharacter.foldCase(Normalizer.normalize(this, Normalizer.Form.NFKC), true)

private fun ChatMessage.matchesText(term: String): Boolean =
    term in text.searchFold() || links.asset?.name?.searchFold()?.contains(term) == true

/** 搜索以折叠后的文本匹配，摘录与标色仍使用原字形。 */
private fun excerpt(source: String, term: String): Triple<String, String, String>? {
    if (term.isEmpty()) return null
    val iterator = BreakIterator.getCharacterInstance().apply { setText(source) }
    val folded = StringBuilder()
    val offsets = mutableListOf<Pair<Int, Int>>()
    var from = iterator.first()
    var until = iterator.next()
    while (until != BreakIterator.DONE) {
        val part = source.substring(from, until).searchFold()
        folded.append(part)
        repeat(part.length) { offsets.add(from to until) }
        from = until
        until = iterator.next()
    }
    val start = folded.indexOf(term)
    if (start < 0) return null
    val first = offsets[start].first
    val last = offsets[start + term.length - 1].second
    val shortenFrom = if (first > 20) iterator.preceding(first - 19) else 0
    val shortenUntil = if (source.length - last > 52) iterator.following(last + 48) else source.length
    val prefix = (if (shortenFrom > 0) "…" else "") + source.substring(shortenFrom, first)
    val suffix = source.substring(last, shortenUntil) + if (shortenUntil < source.length) "…" else ""
    return Triple(prefix, source.substring(first, last), suffix)
}

@Composable
internal fun SearchPage(
    state: AppState,
    model: AppViewModel,
    contactsOnly: Boolean,
    conversationId: String?,
    back: () -> Unit,
    openFriend: (String) -> Unit,
    openHuman: (String) -> Unit,
    openChat: (id: String, anchor: String?) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val index = remember(state.chat.friends, state.chat.groups, state.chat.sharedGroups, state.chat.contacts, state.chat.messagesByConversation) {
        SearchIndex(state.chat)
    }
    val scope = index.title(conversationId.orEmpty())
    val label = when {
        contactsOnly -> "搜索联系人"
        scope != null -> "搜索聊天记录"
        else -> "搜索联系人、群聊、聊天记录"
    }
    val term = query.trim()
    val folded = remember(term) { term.searchFold() }
    val remoteSearch = !contactsOnly && term.isNotEmpty()
    val membership = remember(state.chat.sharedGroups, conversationId) {
        state.chat.sharedGroups.filter { conversationId == null || it.id == conversationId }
            .associate { it.id to (it.membershipId to it.cutoff) }
    }
    var remoteRows by remember(term, membership) { mutableStateOf(emptyList<ChatMessage>()) }
    var remoteBefore by remember(term, membership) { mutableStateOf<Long?>(null) }
    var remoteLoading by remember(term, membership) { mutableStateOf(false) }
    var remoteError by remember(term, membership) { mutableStateOf(false) }
    val jobs = key(term, membership) { rememberCoroutineScope() }
    suspend fun fetch(position: Long?) {
        if (remoteLoading) return
        remoteLoading = true
        remoteError = false
        try {
            val page = model.searchMessages(conversationId, term, position)
            remoteRows = if (position == null) page.messages else remoteRows + page.messages
            remoteBefore = page.nextBefore
        } catch (_: IOException) {
            remoteError = true
        } finally {
            remoteLoading = false
        }
    }
    LaunchedEffect(term, membership, remoteSearch, state.connected) {
        if (remoteSearch && state.connected) {
            delay(250)
            fetch(null)
        }
    }
    val friends = remember(index, term, conversationId) {
        if (term.isEmpty() || conversationId != null) emptyList()
        else index.friends.filter { it.matchesName(term) }.sortedBy(Friend::displayName)
    }
    val groups = remember(index, term, conversationId, contactsOnly) {
        if (term.isEmpty() || contactsOnly || conversationId != null) emptyList()
        else index.groups.values.filter { folded in it.title.searchFold() }.sortedBy(GroupInfo::title)
    }
    val sharedGroups = remember(index, term, conversationId, contactsOnly) {
        if (term.isEmpty() || contactsOnly || conversationId != null) emptyList()
        else index.sharedGroups.values.filter { folded in it.title.searchFold() }.sortedBy { it.title }
    }
    val people = remember(index, term, conversationId) {
        if (term.isEmpty() || conversationId != null) emptyList()
        else index.humanChats.values.filter { it.active && it.matchesName(term) }.sortedBy(HumanContact::displayName)
    }
    val matches by produceState<List<ChatMessage>?>(emptyList(), index, term, conversationId, contactsOnly) {
        if (term.isEmpty() || contactsOnly) {
            value = emptyList()
        } else {
            value = null
            val sources = if (conversationId == null) index.messagesByConversation.values
            else listOf(index.messagesByConversation[conversationId].orEmpty())
            val cached = model.cachedSearchMessages(conversationId, index.historyScopes)
            value = withContext(Dispatchers.Default) {
                (sources.asSequence().flatten() + cached.asSequence()).filter { message ->
                    index.title(message.conversationId) != null &&
                        index.allowed(message) && message.matchesText(folded)
                }.distinctBy(ChatMessage::id).sortedByDescending(ChatMessage::seq).toList()
            }
        }
    }
    val visibleMatches = remember(matches, remoteRows, index, term) {
        if (term.isEmpty()) emptyList()
        else (matches.orEmpty() + remoteRows).filter(index::allowed)
            .filter { it.matchesText(folded) }
            .associateBy(ChatMessage::id).values.sortedByDescending(ChatMessage::seq)
    }
    LaunchedEffect(Unit) {
        if (query.isEmpty()) focus.requestFocus()
    }
    Row(
        modifier = Modifier.fillMaxWidth().background(colors.background)
            .padding(end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = back) {
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = "返回")
        }
        BasicTextField(
            value = query,
            onValueChange = { query = it.take(200) },
            modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = label },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            decorationBox = { field ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .background(colors.surface, RoundedCornerShape(8.dp)).padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Search, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                    Box(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        if (query.isEmpty()) Text(label, color = colors.onSurfaceVariant, maxLines = 1)
                        field()
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = ""; focus.requestFocus(); keyboard?.show() }) {
                            Icon(Icons.Outlined.Close, contentDescription = "清空搜索")
                        }
                    }
                }
            },
        )
    }
    LazyColumn(Modifier.fillMaxSize().background(colors.surface).imePadding()) {
        if (friends.isNotEmpty() || people.isNotEmpty()) item { SearchHeading("联系人") }
        items(people, key = { "human:" + it.id }) { person ->
            SearchResult(
                title = person.displayName,
                detail = person.peer.username,
                avatar = { Avatar(size = 40, imageData = person.peer.avatar) },
                open = {
                    keyboard?.hide()
                    if (contactsOnly) openHuman(person.id) else openChat(checkNotNull(person.conversationId), null)
                },
            )
        }
        items(friends, key = { "friend:" + it.id }) { friend ->
            SearchResult(
                title = friend.displayName,
                detail = friend.nickname.takeIf { it != friend.displayName },
                avatar = { Avatar(size = 40, imageData = friend.avatar) },
                open = {
                    keyboard?.hide()
                    if (contactsOnly) openFriend(friend.id) else openChat(friend.conversationId, null)
                },
            )
        }
        if (groups.isNotEmpty() || sharedGroups.isNotEmpty()) item { SearchHeading("群聊") }
        items(sharedGroups, key = { "shared:" + it.id }) { group ->
            SearchResult(
                title = group.title,
                avatar = { SharedGroupAvatar(group, model, state.connected, size = 40) },
                open = { keyboard?.hide(); openChat(group.id, null) },
            )
        }
        items(groups, key = { "group:" + it.id }) { group ->
            SearchResult(
                title = group.title,
                avatar = { GroupAvatar(group.avatars(state.profile, index.friendsById), size = 40) },
                open = { keyboard?.hide(); openChat(group.id, null) },
            )
        }
        if (matches == null || remoteLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (visibleMatches.isNotEmpty()) item { SearchHeading(scope ?: "聊天记录") }
        items(visibleMatches, key = { "message:" + it.id }) { message ->
            val title = index.title(message.conversationId) ?: return@items
            val asset = message.links.asset
            val detail = if (asset?.name?.searchFold()?.contains(folded) == true) {
                asset.name
            } else {
                message.text.ifBlank { asset?.name.orEmpty() }
            }
            SearchResult(
                title = if (conversationId == null) title
                    else index.sender(message),
                detail = detail,
                match = folded,
                time = messageTime(message.createdAt),
                open = { keyboard?.hide(); openChat(message.conversationId, message.id) },
            )
        }
        if (remoteSearch && !remoteLoading && !state.connected) item {
            SearchHeading("离线 · 显示本机记录")
        } else if (remoteSearch && !remoteLoading && remoteError) item {
            SettingRow("服务器结果加载失败", value = "重试", click = { jobs.launch { fetch(remoteBefore) } })
        } else if (remoteSearch && !remoteLoading && remoteBefore != null) item {
            SettingRow("更早结果", click = { jobs.launch { fetch(remoteBefore) } })
        }
        if (term.isNotEmpty() && friends.isEmpty() && people.isEmpty() && groups.isEmpty() &&
            sharedGroups.isEmpty() && visibleMatches.isEmpty() && matches != null && !remoteLoading && !remoteError &&
            (contactsOnly || state.connected)
        ) {
            item { SearchHeading("没有找到相关结果") }
        }
    }
}

@Composable
private fun SearchHeading(title: String) {
    Text(
        title,
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun SearchResult(
    title: String,
    detail: String? = null,
    match: String = "",
    time: String? = null,
    avatar: (@Composable () -> Unit)? = null,
    open: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = 60.dp)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        avatar?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrBlank()) {
                val colors = MaterialTheme.colorScheme
                val parts = remember(detail, match) { excerpt(detail, match) }
                Text(
                    text = buildAnnotatedString {
                        if (parts == null) append(detail)
                        else {
                            append(parts.first)
                            withStyle(SpanStyle(color = colors.primary)) { append(parts.second) }
                            append(parts.third)
                        }
                    },
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (time != null) Text(time, style = MaterialTheme.typography.labelSmall)
    }
    HorizontalDivider(Modifier.padding(start = if (avatar == null) 18.dp else 70.dp), thickness = 0.5.dp)
}
