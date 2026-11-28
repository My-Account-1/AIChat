package local.aichat.app

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.serialization.NavBackStackSerializer
import androidx.navigation3.ui.NavDisplay
import java.io.File
import java.util.UUID
import kotlinx.serialization.Serializable
import local.aichat.feature.HomePage
import local.aichat.feature.ChatSearchState
import local.aichat.feature.SearchPage
import local.aichat.feature.TabBar
import local.aichat.feature.accounts.*
import local.aichat.feature.characters.*
import local.aichat.feature.chat.ActiveChatEntry
import local.aichat.feature.chat.ConversationTarget
import local.aichat.feature.chat.PagedConversation
import local.aichat.feature.chat.rememberChatAttachmentOwner
import local.aichat.feature.chat.rememberVoiceSubmission
import local.aichat.feature.contacts.*
import local.aichat.data.ContactChange
import local.aichat.data.MemoryReadScope
import local.aichat.feature.groups.*
import local.aichat.feature.memory.MemoryScreen
import local.aichat.feature.memory.MemorySearchState
import local.aichat.feature.moments.MomentsPage
import local.aichat.feature.moments.PublishMomentPage
import local.aichat.platform.MessageDestination
import local.aichat.ui.ChatTheme
import org.json.JSONObject

@Serializable
private sealed interface Page {
    @Serializable
    data object Home : Page
    @Serializable
    data object Server : Page
    @Serializable
    data object Profile : Page
    @Serializable
    data object Nickname : Page
    @Serializable
    data object Settings : Page
    @Serializable
    data object Defaults : Page
    @Serializable
    data object Limits : Page
    @Serializable
    data object ChoosePreset : Page
    @Serializable
    data object AddContact : Page
    @Serializable
    data class FindPerson(val account: String = "") : Page
    @Serializable
    data object ContactRequests : Page
    @Serializable
    data object StoppedContacts : Page
    @Serializable
    data object Presets : Page
    @Serializable
    data object NewGroup : Page
    @Serializable
    data object GroupKind : Page
    @Serializable
    data class NewSharedGroup(val source: String? = null) : Page
    @Serializable
    data object Moments : Page
    @Serializable
    data object PublishMoment : Page
    @Serializable
    data class Search(val contactsOnly: Boolean = false, val conversationId: String? = null) : Page
    @Serializable
    data class Role(val id: String, val fromGroup: Boolean = false) : Page
    @Serializable
    data class RoleRemark(val roleId: String, val before: String) : Page
    @Serializable
    data class FriendSettings(val roleId: String) : Page
    @Serializable
    data class PrivateChat(val roleId: String, val anchor: String? = null) : Page
    @Serializable
    data class HumanChat(val peerId: String, val anchor: String? = null) : Page
    @Serializable
    data class HumanProfile(val peerId: String) : Page
    @Serializable
    data class HumanRemark(val peerId: String) : Page
    @Serializable
    data class GroupChat(val id: String, val anchor: String? = null) : Page
    @Serializable
    data class GroupInfo(val id: String) : Page
    @Serializable
    data class GroupMembers(val id: String) : Page
    @Serializable
    data class SharedChat(val id: String, val anchor: String? = null) : Page
    @Serializable
    data class SharedInfo(val id: String) : Page
    @Serializable
    data class SharedRoster(val id: String) : Page
    @Serializable
    data class SharedPerson(val id: String, val member: String, val name: String, val role: Boolean) : Page
    @Serializable
    data class SharedInvite(val id: String) : Page
    @Serializable
    data class SharedEdit(val id: String, val field: String) : Page
    @Serializable
    data class SharedRoles(val id: String) : Page
    @Serializable
    data class SharedRolePicker(val id: String) : Page
    @Serializable
    data class SharedRole(val id: String, val roleId: String) : Page
    @Serializable
    data class CommonGroups(val roleId: String? = null) : Page
    @Serializable
    data class Memory(val roleId: String, val source: String? = null, val anchor: String? = null) : Page
    @Serializable
    data class Editor(
        val kind: CharacterEditKind,
        val seed: String,
        val entityId: String? = null,
        val remark: String = "",
    ) : Page

    fun conversationId(state: AppState): String? = when (this) {
        is PrivateChat -> state.chat.friends.firstOrNull { it.id == roleId }?.conversationId
        is HumanChat -> state.chat.contacts.firstOrNull { it.id == peerId }?.conversationId
        is GroupChat -> id
        is SharedChat -> id
        else -> null
    }

    fun available(state: AppState): Boolean {
        fun role(id: String, showRevoked: Boolean = false) =
            state.chat.friends.any { it.id == id && (showRevoked || it.state != "revoked") }
        val access = state.chat.historyAccess
        fun group(id: String) = id in access
        fun person(id: String) = state.chat.contacts.any { it.id == id && it.visible }
        fun shared(id: String, activeOnly: Boolean = false) =
            access[id]?.let { !activeOnly || it.canSend } == true
        return when (this) {
            is Role -> role(id, showRevoked = fromGroup)
            is RoleRemark -> role(roleId)
            is FriendSettings -> role(roleId)
            is PrivateChat, is HumanChat, is GroupChat, is SharedChat -> conversationId(state) in access
            is HumanProfile -> person(peerId)
            is HumanRemark -> person(peerId)
            is GroupInfo -> group(id)
            is GroupMembers -> group(id)
            is SharedInfo -> shared(id)
            is SharedRoster -> shared(id)
            is SharedPerson -> shared(id)
            is SharedInvite -> shared(id, activeOnly = true)
            is SharedEdit -> shared(id, activeOnly = true)
            is SharedRoles -> shared(id, activeOnly = true)
            is SharedRolePicker -> shared(id, activeOnly = true)
            is SharedRole -> state.chat.sharedGroups.any { group ->
                group.id == id && group.canManageRole(state.profile?.id, roleId)
            }
            is NewSharedGroup -> source == null || group(source)
            is CommonGroups -> roleId == null || role(roleId)
            is Search -> conversationId == null || conversationId in access
            is Memory -> role(roleId)
            is Editor -> when (kind) {
                CharacterEditKind.EditRole -> role(checkNotNull(entityId))
                CharacterEditKind.EditPreset -> state.chat.presets.any { it.id == entityId }
                else -> true
            }
            else -> true
        }
    }
}

/** 相同页面可以从不同来源打开，各返回层独立保留身份和滚动状态。 */
@Serializable
private data class Entry(
    val page: Page,
    val key: String = UUID.randomUUID().toString(),
) : NavKey

@Composable
internal fun AppNavigation(
    state: AppState,
    model: AppViewModel,
    notificationDestination: MessageDestination?,
    clearDestination: () -> Unit,
    requestNotifications: () -> Unit,
    notificationSettings: () -> Unit,
) {
    var navIdentity by rememberSaveable { mutableStateOf(state.identityKey) }
    val stack = rememberSerializable(serializer = NavBackStackSerializer(Entry.serializer())) {
        NavBackStack(Entry(Page.Home))
    }
    val entries = stack.toList()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val entryDecorators = listOf(
        rememberSaveableStateHolderNavEntryDecorator<Entry>(),
        rememberViewModelStoreNavEntryDecorator<Entry>(),
    )
    var editorAvatarPaths by rememberSaveable(
        stateSaver = listSaver<Map<String, String>, String>(
            save = { paths -> paths.entries.flatMap { listOf(it.key, it.value) } },
            restore = { saved -> saved.chunked(2).associate { (key, path) -> key to path } },
        ),
    ) { mutableStateOf(emptyMap()) }
    val memorySearches = remember(navIdentity, state.chat.snapshotEpoch) { mutableMapOf<String, MemorySearchState>() }
    val chatSearches = remember(navIdentity, state.chat.snapshotEpoch) { mutableMapOf<String, ChatSearchState>() }
    val snackbar = remember { SnackbarHostState() }
    var navigationActive by remember { mutableStateOf(true) }
    // Activity 重建时 ViewModel 中仍可能有旧页面发出的请求。
    DisposableEffect(Unit) {
        onDispose { navigationActive = false }
    }
    val entry = entries.last()
    val page = entry.page
    fun isCurrentEntry(expected: Entry): Boolean = navigationActive && stack.lastOrNull() == expected
    val actionOrigin = remember(entry, state.accountScope) {
        val account = state.accountScope
        ActionOrigin(entryKey = entry.key) {
            val live = model.state.value
            isCurrentEntry(entry) && live.initialized && navIdentity == live.identityKey &&
                page.available(live) && account != null && model.isCurrentAccount(account)
        }
    }
    val visiblePage = state.initialized && navIdentity == state.identityKey && page.available(state)
    SideEffect {
        model.syncConfirmationPage(
            entry.key.takeIf { visiblePage && (page is Page.GroupInfo || page is Page.SharedInfo || page is Page.FriendSettings) },
        )
    }
    val conversationId = if (visiblePage && state.signedIn) page.conversationId(state) else null
    val attachmentOwner = rememberChatAttachmentOwner(
        model = model,
        initialized = state.initialized,
        currentActiveEntry = { liveState ->
            val currentIdentity = navIdentity
            val currentEntry = stack.lastOrNull()
            val currentPage = currentEntry?.page
            val currentConversation = if (
                navigationActive &&
                currentEntry != null &&
                currentPage != null &&
                liveState.initialized &&
                liveState.signedIn &&
                currentIdentity == liveState.identityKey &&
                currentPage.available(liveState)
            ) currentPage.conversationId(liveState) else null
            if (currentEntry != null && currentConversation != null) {
                ActiveChatEntry(
                    entryKey = currentEntry.key,
                    conversationId = currentConversation,
                    identityKey = currentIdentity,
                )
            } else {
                null
            }
        },
    )
    val voiceSubmission = rememberVoiceSubmission(
        account = state.identityKey,
        conversation = conversationId,
        access = conversationId?.let { state.chat.historyAccess[it] },
    )

    fun removeEditorAvatar(key: String) {
        editorAvatarPaths[key]?.let { path ->
            editorAvatarPaths = editorAvatarPaths - key
            File(path).delete()
        }
    }

    LaunchedEffect(entries, memorySearches, chatSearches, editorAvatarPaths) {
        val entryKeys = entries.mapTo(hashSetOf(), Entry::key)
        memorySearches.keys.retainAll(entryKeys)
        chatSearches.keys.retainAll(entryKeys)
        val activeEditorKeys = entries.filter { it.page is Page.Editor }.mapTo(hashSetOf(), Entry::key)
        val staleKeys = editorAvatarPaths.keys - activeEditorKeys
        if (staleKeys.isNotEmpty()) {
            val stalePaths = staleKeys.mapNotNull { editorAvatarPaths[it] }
            editorAvatarPaths = editorAvatarPaths - staleKeys
            stalePaths.forEach { File(it).delete() }
        }
    }

    fun push(next: Page) {
        model.syncConfirmationPage(null)
        stack.add(Entry(next))
    }

    fun back() {
        if (stack.size <= 1) return
        model.syncConfirmationPage(null)
        removeEditorAvatar(stack.removeAt(stack.lastIndex).key)
    }

    fun replace(next: Page, reset: Boolean = false) {
        val previous = stack.last()
        if (reset || next != previous.page) model.syncConfirmationPage(null)
        stack[stack.lastIndex] = if (reset) Entry(next) else previous.copy(page = next)
        if (reset) removeEditorAvatar(previous.key)
    }
    fun edit(kind: CharacterEditKind, config: JSONObject, id: String? = null, remark: String = "") {
        push(Page.Editor(kind = kind, seed = config.toString(), entityId = id, remark = remark))
    }
    fun open(next: Page) {
        if (stack.getOrNull(stack.lastIndex - 1)?.page == next) back() else push(next)
    }

    fun sharedPerson(group: String, id: String, name: String, role: Boolean): Page = when {
        state.chat.friends.any { it.id == id } -> Page.Role(id, fromGroup = true)
        state.chat.contacts.any { it.id == id && it.visible } -> Page.HumanProfile(id)
        else -> Page.SharedPerson(group, id, name, role)
    }
    fun destination(id: String, anchor: String? = null): Page {
        if (state.chat.sharedGroups.any { it.id == id }) return Page.SharedChat(id, anchor)
        state.chat.contacts.firstOrNull { it.conversationId == id }?.let { return Page.HumanChat(it.id, anchor) }
        state.chat.friends.firstOrNull { it.conversationId == id }?.let { return Page.PrivateChat(it.id, anchor) }
        return Page.GroupChat(id, anchor)
    }

    LaunchedEffect(state.pendingAlerts, state.followingConversation, navIdentity) {
        model.deliverAlerts(navIdentity)
    }
    LaunchedEffect(state.initialized, navIdentity, notificationDestination) {
        val target = notificationDestination ?: return@LaunchedEffect
        if (!state.initialized || navIdentity != state.identityKey) return@LaunchedEffect
        if (state.signedIn && target.identity == state.identityKey) {
            val summary = state.chat.visibleConversations.firstOrNull { it.id == target.conversationId }
            if (summary != null) {
                val next = destination(summary.id)
                if (next != page && next.available(state)) open(next)
            }
        }
        clearDestination()
    }
    LaunchedEffect(state.signedIn) {
        if (state.signedIn) requestNotifications()
    }
    val actionError = state.actionError?.takeIf {
        visiblePage && it.origin.entryKey == entry.key && it.origin.isCurrent()
    }
    val globalError = state.errorNotice
    LaunchedEffect(globalError, actionError.takeIf { globalError == null }) {
        if (globalError != null) {
            snackbar.showSnackbar(globalError.message)
            model.clearError(globalError)
        } else if (actionError != null) {
            snackbar.showSnackbar(actionError.message)
            model.clearActionError(actionError)
        }
    }
    LaunchedEffect(state.actionError, actionError) {
        val hidden = state.actionError
        if (hidden != null && hidden !== actionError) model.clearActionError(hidden)
    }
    LaunchedEffect(state.initialized, state.identityKey) {
        if (!state.initialized || navIdentity == state.identityKey) return@LaunchedEffect
        stack.forEach { removeEditorAvatar(it.key) }
        Snapshot.withMutableSnapshot {
            navIdentity = state.identityKey
            tab = 0
            stack.clear()
            stack.add(Entry(Page.Home))
        }
    }
    LaunchedEffect(state.accountScope, state.momentDraftExits, navIdentity, entries) {
        val account = state.accountScope ?: return@LaunchedEffect
        if (navIdentity != state.identityKey) return@LaunchedEffect
        val closed = model.completedMomentDraftExits(account)
        val removed = stack.filter { it.page == Page.PublishMoment && it.key in closed }
        stack.removeAll(removed.toSet())
    }
    LaunchedEffect(
        entries,
        navIdentity,
        state.identityKey,
        state.signedIn,
        state.profile?.id,
        state.chat.friends,
        state.chat.groups,
        state.chat.presets,
        state.chat.contacts,
        state.chat.sharedGroups,
        state.chat.historyAccess,
    ) {
        if (!state.signedIn || navIdentity != state.identityKey) return@LaunchedEffect
        val prefix = stack.takeWhile { it.page.available(state) }
        stack.drop(prefix.size).forEach { removeEditorAvatar(it.key) }
        val valid = prefix.map { item ->
            val memory = item.page
            if (memory is Page.Memory && memory.source != null &&
                memory.source != "moments" &&
                !state.chat.groups.any { it.id == memory.source } &&
                !state.chat.sharedGroups.any { it.id == memory.source }
            ) item.copy(page = memory.copy(source = null, anchor = null)) else item
        }
        if (stack.toList() != valid) {
            Snapshot.withMutableSnapshot {
                stack.clear()
                stack.addAll(valid)
            }
        }
    }
    ChatTheme {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(hostState = snackbar) },
            bottomBar = {
                if (state.signedIn && page == Page.Home && navIdentity == state.identityKey) {
                    TabBar(
                        tab = tab,
                        select = { tab = it },
                        totalUnread = state.chat.visibleConversations.sumOf { it.unread },
                        requests = state.chat.contacts.count { it.incoming },
                    )
                }
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                if (!state.initialized) {
                    val retry = when {
                        state.startupState == StartupState.Failed -> model::retryStartup
                        state.sessionRecovery == SessionRecoveryState.Failed -> model::retrySessionRefresh
                        else -> null
                    }
                    val loading = state.startupState == StartupState.Restoring ||
                        state.sessionRecovery == SessionRecoveryState.Recovering
                    when {
                        retry != null -> Box(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    state.startupStorageError ?: "本机存储读取失败",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Button(onClick = retry) {
                                    Text("重试")
                                }
                            }
                        }
                        loading -> Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    return@Column
                }
                // 导航条目按栈缓存，渲染时读取当前页面及最新投影。
                val renderEntry by rememberUpdatedState<@Composable (Entry) -> Unit> { displayed ->
                    if (displayed != entry || !visiblePage) return@rememberUpdatedState
                    when {
                        page == Page.Server -> ServerPage(
                            state = state,
                            save = { address ->
                                model.selectServer(address) { if (isCurrentEntry(entry)) back() }
                            },
                            back = ::back,
                        )
                        !state.signedIn -> LoginPage(state, login = model::login, server = { push(Page.Server) })
                        else -> when (page) {
                            Page.Home -> HomePage(
                                state = state,
                                model = model,
                                tab = tab,
                                profile = { push(Page.Profile) },
                                settings = { push(Page.Settings) },
                                add = { push(Page.AddContact) },
                                presets = { push(Page.Presets) },
                                open = { id, chatting ->
                                    push(if (chatting) Page.PrivateChat(id) else Page.Role(id))
                                },
                                openHuman = { id, chatting ->
                                    push(if (chatting) Page.HumanChat(id) else Page.HumanProfile(id))
                                },
                                requests = { push(Page.ContactRequests) },
                                groupDirectory = { push(Page.CommonGroups()) },
                                createGroup = { push(Page.GroupKind) },
                                openGroup = { push(destination(it)) },
                                moments = { push(Page.Moments) },
                                search = { push(Page.Search(contactsOnly = tab == 1)) },
                            )
                            is Page.Search -> SearchPage(
                                state = state,
                                model = model,
                                contactsOnly = page.contactsOnly,
                                conversationId = page.conversationId,
                                searchState = chatSearches.getOrPut(entry.key, ::ChatSearchState),
                                back = ::back,
                                openFriend = { push(Page.Role(it)) },
                                openHuman = { push(Page.HumanProfile(it)) },
                                openChat = { id, anchor -> push(destination(id, anchor)) },
                            )
                            Page.Moments -> MomentsPage(
                                state = state,
                                model = model,
                                origin = actionOrigin,
                                back = ::back,
                                publish = { push(Page.PublishMoment) },
                                openAuthor = { id ->
                                    push(if (id == state.profile?.id) Page.Profile else Page.Role(id))
                                },
                            )
                            Page.PublishMoment -> PublishMomentPage(
                                state = state,
                                model = model,
                                origin = actionOrigin,
                                back = ::back,
                                saved = { if (isCurrentEntry(entry)) back() },
                            )
                            Page.Profile -> ProfilePage(state, model, actionOrigin, nickname = { push(Page.Nickname) }, back = ::back)
                            Page.Nickname -> NicknamePage(
                                state = state,
                                save = { value ->
                                    model.nickname(actionOrigin, value) { if (isCurrentEntry(entry)) back() }
                                },
                                back = ::back,
                            )
                            Page.Settings -> SettingsPage(
                                state = state,
                                server = { push(Page.Server) },
                                logout = model::logout,
                                back = ::back,
                                defaults = { push(Page.Defaults) },
                                activity = { push(Page.Limits) },
                                preview = model::setPreview,
                                notifications = notificationSettings,
                                stoppedContacts = { push(Page.StoppedContacts) },
                            )
                            Page.Defaults -> DefaultModelsPage(
                                state,
                                back = ::back,
                                save = { prepare, reply ->
                                    model.defaults(actionOrigin, prepare, reply) { if (isCurrentEntry(entry)) back() }
                                },
                            )
                            Page.Limits -> ActivityLimitsPage(
                                state,
                                save = { value, saved ->
                                    model.activityLimits(actionOrigin, value) { if (isCurrentEntry(entry)) saved() }
                                },
                                back = ::back,
                            )
                            Page.ChoosePreset -> PresetChooser(state, back = ::back) { config ->
                                edit(CharacterEditKind.NewRole, config ?: state.chat.defaults)
                            }
                            Page.AddContact -> AddContactPage(
                                find = { push(Page.FindPerson()) },
                                addRole = { push(Page.ChoosePreset) },
                                back = ::back,
                            )
                            is Page.FindPerson -> FindPersonPage(
                                state, model, actionOrigin, back = ::back, open = { push(Page.HumanProfile(it)) },
                                initialAccount = page.account,
                            )
                            Page.ContactRequests -> ContactRequestsPage(
                                state = state,
                                accept = { contact ->
                                    model.acceptContact(actionOrigin, contact.id, checkNotNull(contact.requestId)) {
                                        if (isCurrentEntry(entry)) push(Page.HumanProfile(contact.id))
                                    }
                                },
                                find = { push(Page.FindPerson()) },
                                back = ::back,
                            )
                            Page.StoppedContacts -> StoppedContactsPage(state, model, actionOrigin, back = ::back)
                            is Page.HumanProfile -> HumanProfilePage(
                                contact = state.chat.contacts.first { it.id == page.peerId },
                                state = state,
                                model = model,
                                origin = actionOrigin,
                                back = ::back,
                                chat = { open(Page.HumanChat(page.peerId)) },
                                remark = { push(Page.HumanRemark(page.peerId)) },
                            )
                            is Page.HumanRemark -> {
                                val contact = state.chat.contacts.first { it.id == page.peerId }
                                ContactRemarkPage(contact.remark, busy = state.isBusy(ActionTarget.Contact(contact.id)), back = ::back, save = { value ->
                                    model.changeContact(actionOrigin, contact, ContactChange.Remark, remark = value) {
                                        if (isCurrentEntry(entry)) back()
                                    }
                                })
                            }
                            Page.Presets -> PresetManager(
                                state = state,
                                model = model,
                                back = ::back,
                                create = { edit(CharacterEditKind.NewPreset, state.chat.defaults) },
                                edit = { edit(CharacterEditKind.EditPreset, it.config, id = it.id) },
                                delete = { account, id -> model.deletePreset(actionOrigin, id = id, account = account) },
                            )
                            is Page.Editor -> CharacterEditor(
                                state = state,
                                busy = state.isBusy(
                                    if (page.kind.preset) ActionTarget.Preset(page.entityId ?: entry.key)
                                    else ActionTarget.Role(page.entityId ?: entry.key),
                                ),
                                mode = page.kind,
                                seed = page.seed,
                                initialRemark = page.remark,
                                back = ::back,
                                onAvatarCacheChanged = { path ->
                                    if (stack.any { it.key == entry.key && it.page is Page.Editor }) {
                                        editorAvatarPaths = if (path == null) {
                                            editorAvatarPaths - entry.key
                                        } else {
                                            editorAvatarPaths + (entry.key to path)
                                        }
                                    } else if (path != null) {
                                        File(path).delete()
                                    }
                                },
                                save = { config, remark ->
                                    model.saveCharacter(
                                        origin = actionOrigin,
                                        config = config,
                                        remark = remark,
                                        roleId = page.entityId?.takeIf { page.kind == CharacterEditKind.EditRole },
                                        presetId = page.entityId?.takeIf { page.kind == CharacterEditKind.EditPreset },
                                        requestId = entry.key,
                                        isPreset = page.kind.preset,
                                    ) { id ->
                                        if (isCurrentEntry(entry)) {
                                            back()
                                            if (page.kind == CharacterEditKind.NewRole) {
                                                back()
                                                if (stack.last().page == Page.AddContact) back()
                                                push(Page.Role(id))
                                            }
                                        }
                                    }
                                },
                            )
                            is Page.Role -> {
                                val friend = state.chat.friends.first { it.id == page.id }
                                FriendPage(
                                    state = state,
                                    friend = friend,
                                    back = ::back,
                                    chat = { open(Page.PrivateChat(friend.id)) },
                                    edit = { push(Page.FriendSettings(friend.id)) },
                                    memory = { push(Page.Memory(friend.id)) },
                                    remark = { push(Page.RoleRemark(friend.id, friend.remark)) },
                                    commonGroups = { push(Page.CommonGroups(friend.id)) },
                                )
                            }
                            is Page.RoleRemark -> ContactRemarkPage(
                                initial = page.before, busy = state.isBusy(ActionTarget.Role(page.roleId)), back = ::back,
                                save = { value ->
                                    model.roleRemark(actionOrigin, page.roleId, page.before, value) {
                                        if (isCurrentEntry(entry)) back()
                                    }
                                },
                            )
                            is Page.FriendSettings -> {
                                val friend = state.chat.friends.first { it.id == page.roleId }
                                FriendSettings(
                                    origin = actionOrigin,
                                    state = state,
                                    friend = friend,
                                    model = model,
                                    back = ::back,
                                    edit = { edit(CharacterEditKind.EditRole, friend.config, friend.id) },
                                )
                            }
                            is Page.CommonGroups -> GroupDirectory(
                                friends = state.chat.friends.associateBy { it.id },
                                account = state.profile,
                                conversations = state.chat.conversations,
                                shared = state.chat.sharedGroups.filter { group ->
                                    if (page.roleId == null) group.id in state.chat.historyAccess
                                    else group.active && group.members.any { it.id == page.roleId }
                                },
                                model = model,
                                connected = state.connected,
                                common = page.roleId != null,
                                groups = state.chat.groups.filter { item ->
                                    item.id in state.chat.historyAccess &&
                                        (page.roleId == null || item.members.any { it.active && it.roleId == page.roleId })
                                },
                                back = ::back,
                                open = { push(Page.GroupChat(it)) },
                                openShared = { push(Page.SharedChat(it)) },
                            )
                            Page.GroupKind -> GroupKindPage(
                                back = ::back,
                                personal = { push(Page.NewGroup) },
                                shared = { push(Page.NewSharedGroup()) },
                            )
                            Page.NewGroup -> SelectGroupMembers(
                                state = state, busy = state.isBusy(ActionTarget.Group(entry.key)), group = null, back = ::back,
                            ) { title, added, _ ->
                                model.createGroup(origin = actionOrigin, requestId = entry.key, title = title, roles = added) { id ->
                                    if (isCurrentEntry(entry)) {
                                        back()
                                        back()
                                        push(Page.GroupChat(id))
                                    }
                                }
                            }
                            is Page.NewSharedGroup -> SelectSharedFriends(
                                state = state, targetId = entry.key, group = null, back = ::back,
                                source = state.chat.groups.firstOrNull { it.id == page.source },
                            ) { title, friends, roles ->
                                model.createSharedGroup(actionOrigin, entry.key, title, friends, roles) {
                                    if (isCurrentEntry(entry)) {
                                        if (page.source == null) {
                                            back()
                                            back()
                                            push(Page.SharedChat(entry.key))
                                        } else replace(Page.SharedChat(entry.key), reset = true)
                                    }
                                }
                            }
                            is Page.SharedChat -> PagedConversation(
                                state = state,
                                target = ConversationTarget.Shared(state.chat.sharedGroups.first { it.id == page.id }),
                                model = model,
                                origin = actionOrigin,
                                attachmentOwner = attachmentOwner,
                                voiceSubmission = voiceSubmission,
                                anchor = page.anchor,
                                back = ::back,
                                info = { push(Page.SharedInfo(page.id)) },
                                search = { push(Page.Search(conversationId = page.id)) },
                                locate = { push(Page.SharedChat(page.id, it)) },
                                memberProfile = { id, name, role -> push(sharedPerson(page.id, id, name, role)) },
                                latest = { if (isCurrentEntry(entry)) replace(page.copy(anchor = null), reset = true) },
                            )
                            is Page.SharedInfo -> SharedGroupSettings(
                                origin = actionOrigin,
                                state = state,
                                group = state.chat.sharedGroups.first { it.id == page.id },
                                model = model,
                                back = ::back,
                                members = { push(Page.SharedRoster(page.id)) },
                                profile = { member -> push(sharedPerson(page.id, member.id, member.displayName, member.isRole)) },
                                invite = { push(Page.SharedInvite(page.id)) },
                                search = { push(Page.Search(conversationId = page.id)) },
                                edit = { push(Page.SharedEdit(page.id, it)) },
                                roles = { push(Page.SharedRoles(page.id)) },
                            )
                            is Page.SharedRoster -> SharedRosterPage(
                                state, state.chat.sharedGroups.first { it.id == page.id }, model, actionOrigin, back = ::back,
                                profile = { member -> push(sharedPerson(page.id, member.id, member.displayName, member.isRole)) },
                            )
                            is Page.SharedPerson -> SharedPersonPage(
                                state = state, group = state.chat.sharedGroups.first { it.id == page.id },
                                memberId = page.member, name = page.name, role = page.role, model = model, origin = actionOrigin, back = ::back,
                                add = { push(Page.FindPerson(it)) },
                                openContact = {
                                    if (isCurrentEntry(entry)) replace(Page.HumanProfile(page.member), reset = true)
                                },
                            )
                            is Page.SharedInvite -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                SelectSharedFriends(
                                    state = state,
                                    targetId = group.id,
                                    group = group,
                                    back = ::back,
                                    settled = { if (isCurrentEntry(entry)) back() },
                                    model = model,
                                    invite = { targetGroup, inviteId, friends, onCompleted ->
                                        state.accountScope?.let { account ->
                                            model.inviteShared(actionOrigin, account, targetGroup, inviteId, friends, onCompleted)
                                        }
                                    },
                                )
                            }
                            is Page.SharedRoles -> SharedRolesPage(
                                state = state, group = state.chat.sharedGroups.first { it.id == page.id }, model = model,
                                back = ::back, add = { push(Page.SharedRolePicker(page.id)) },
                                open = { push(Page.SharedRole(page.id, it)) },
                            )
                            is Page.SharedRolePicker -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                SelectSharedRoles(state, group, back = ::back) { roles ->
                                    model.addSharedRoles(actionOrigin, group, roles) {
                                        if (isCurrentEntry(entry)) back()
                                    }
                                }
                            }
                            is Page.SharedRole -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                SharedRolePage(state, group, group.members.first { it.id == page.roleId }, model, actionOrigin, back = ::back)
                            }
                            is Page.SharedEdit -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                val initial = if (page.field == "title") group.title else
                                    group.members.firstOrNull { it.id == state.profile?.id }?.nickname.orEmpty()
                                SharedGroupEdit(page.field, initial, state.isBusy(ActionTarget.Group(group.id)), back = ::back) { value ->
                                    model.editShared(actionOrigin, group, page.field, value) { if (isCurrentEntry(entry)) back() }
                                }
                            }
                            is Page.GroupMembers -> {
                                val group = state.chat.groups.first { it.id == page.id }
                                SelectGroupMembers(
                                    state, busy = state.isBusy(ActionTarget.Group(group.id)), group = group, model = model, back = ::back,
                                    rename = { account, role, name ->
                                        model.groupNickname(
                                            origin = actionOrigin,
                                            id = group.id,
                                            roleId = role,
                                            value = name,
                                            account = account,
                                        )
                                    },
                                ) { _, added, removed ->
                                    model.groupMembers(
                                        origin = actionOrigin, id = group.id, added = added, removed = removed,
                                    ) { if (isCurrentEntry(entry)) back() }
                                }
                            }
                            is Page.GroupInfo -> GroupSettings(
                                origin = actionOrigin,
                                state = state,
                                group = state.chat.groups.first { it.id == page.id },
                                model = model,
                                back = ::back,
                                manage = { push(Page.GroupMembers(page.id)) },
                                profile = { push(Page.Role(it, fromGroup = true)) },
                                selfProfile = { push(Page.Profile) },
                                search = { push(Page.Search(conversationId = page.id)) },
                                copyToShared = { push(Page.NewSharedGroup(page.id)) },
                            )
                            is Page.GroupChat -> PagedConversation(
                                state = state,
                                target = ConversationTarget.Group(state.chat.groups.first { it.id == page.id }),
                                model = model,
                                origin = actionOrigin,
                                attachmentOwner = attachmentOwner,
                                voiceSubmission = voiceSubmission,
                                back = ::back,
                                info = { push(Page.GroupInfo(page.id)) },
                                search = { push(Page.Search(conversationId = page.id)) },
                                anchor = page.anchor,
                                locate = { push(page.copy(anchor = it)) },
                                latest = { if (isCurrentEntry(entry)) replace(page.copy(anchor = null), reset = true) },
                                memberProfile = { id, _, _ -> push(Page.Role(id, fromGroup = true)) },
                            )
                            is Page.Memory -> {
                                val friend = state.chat.friends.first { it.id == page.roleId }
                                MemoryScreen(
                                    friend = friend,
                                    readScope = MemoryReadScope(
                                        account = checkNotNull(state.accountScope),
                                        snapshot = state.chat.snapshotEpoch,
                                        roleId = friend.id,
                                        revision = state.chat.memoryRevisions[friend.id] ?: 0,
                                    ),
                                    anchorId = page.anchor,
                                    conversationId = page.source,
                                    model = model,
                                    connected = state.connected,
                                    searchState = memorySearches.getOrPut(entry.key, ::MemorySearchState),
                                    canOpenChat = page.source == null ||
                                        state.chat.sharedGroups.any { it.id == page.source } ||
                                        state.chat.groups.any { it.id == page.source && it.state != "dissolved" },
                                    back = ::back,
                                    select = { replace(page.copy(anchor = it)) },
                                    selectSource = { replace(page.copy(source = it, anchor = null)) },
                                    openChat = {
                                        val source = page.source
                                        push(when {
                                            source == null -> Page.PrivateChat(friend.id, page.anchor)
                                            state.chat.sharedGroups.any { it.id == source } -> Page.SharedChat(source, page.anchor)
                                            else -> Page.GroupChat(source, page.anchor)
                                        })
                                    },
                                )
                            }
                            is Page.PrivateChat -> PagedConversation(
                                state = state,
                                target = ConversationTarget.Direct(state.chat.friends.first { it.id == page.roleId }),
                                model = model,
                                origin = actionOrigin,
                                attachmentOwner = attachmentOwner,
                                voiceSubmission = voiceSubmission,
                                back = ::back,
                                info = { push(Page.Role(page.roleId)) },
                                search = {
                                    val friend = state.chat.friends.first { it.id == page.roleId }
                                    push(Page.Search(conversationId = friend.conversationId))
                                },
                                anchor = page.anchor,
                                locate = { push(page.copy(anchor = it)) },
                                latest = { if (isCurrentEntry(entry)) replace(page.copy(anchor = null), reset = true) },
                            )
                            is Page.HumanChat -> {
                                val contact = state.chat.contacts.first { it.id == page.peerId }
                                PagedConversation(
                                    state = state,
                                    target = ConversationTarget.Human(contact),
                                    model = model,
                                    origin = actionOrigin,
                                    attachmentOwner = attachmentOwner,
                                    voiceSubmission = voiceSubmission,
                                    back = ::back,
                                    info = { open(Page.HumanProfile(page.peerId)) },
                                    search = { push(Page.Search(conversationId = contact.conversationId)) },
                                    anchor = page.anchor,
                                    locate = { push(page.copy(anchor = it)) },
                                    latest = { if (isCurrentEntry(entry)) replace(page.copy(anchor = null), reset = true) },
                                )
                            }
                            Page.Server -> Unit
                        }
                    }
                }
                NavDisplay(
                    backStack = stack,
                    onBack = ::back,
                    entryDecorators = entryDecorators,
                    transitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                    popTransitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                    predictivePopTransitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                    entryProvider = { displayed ->
                        NavEntry(key = displayed, contentKey = displayed.key) { current ->
                            Column(Modifier.fillMaxSize()) {
                                renderEntry(current)
                            }
                        }
                    },
                )
            }
        }
    }
}
