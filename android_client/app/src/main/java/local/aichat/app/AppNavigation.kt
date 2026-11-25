package local.aichat.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import java.io.Serializable
import java.util.UUID
import local.aichat.feature.HomePage
import local.aichat.feature.ChatSearchState
import local.aichat.feature.SearchPage
import local.aichat.feature.TabBar
import local.aichat.feature.accounts.*
import local.aichat.feature.characters.*
import local.aichat.feature.chat.ConversationTarget
import local.aichat.feature.chat.PagedConversation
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

private sealed interface Page : Serializable {
    data object Home : Page
    data object Server : Page
    data object Profile : Page
    data object Nickname : Page
    data object Settings : Page
    data object Defaults : Page
    data object Limits : Page
    data object ChoosePreset : Page
    data object AddContact : Page
    data class FindPerson(val account: String = "") : Page
    data object ContactRequests : Page
    data object StoppedContacts : Page
    data object Presets : Page
    data object NewGroup : Page
    data object GroupKind : Page
    data class NewSharedGroup(val source: String? = null) : Page
    data object Moments : Page
    data object PublishMoment : Page
    data class Search(val contactsOnly: Boolean = false, val conversationId: String? = null) : Page
    data class Role(val id: String, val fromGroup: Boolean = false) : Page
    data class RoleRemark(val roleId: String, val before: String) : Page
    data class FriendSettings(val roleId: String) : Page
    data class PrivateChat(val roleId: String, val anchor: String? = null) : Page
    data class HumanChat(val peerId: String, val anchor: String? = null) : Page
    data class HumanProfile(val peerId: String) : Page
    data class HumanRemark(val peerId: String) : Page
    data class GroupChat(val id: String, val anchor: String? = null) : Page
    data class GroupInfo(val id: String) : Page
    data class GroupMembers(val id: String) : Page
    data class SharedChat(val id: String, val anchor: String? = null) : Page
    data class SharedInfo(val id: String) : Page
    data class SharedRoster(val id: String) : Page
    data class SharedPerson(val id: String, val member: String, val name: String, val role: Boolean) : Page
    data class SharedInvite(val id: String) : Page
    data class SharedEdit(val id: String, val field: String) : Page
    data class SharedRoles(val id: String) : Page
    data class SharedRolePicker(val id: String) : Page
    data class SharedRole(val id: String, val roleId: String) : Page
    data class CommonGroups(val roleId: String? = null) : Page
    data class Memory(val roleId: String, val source: String? = null, val anchor: String? = null) : Page
    data class Editor(
        val kind: CharacterEditKind,
        val seed: String,
        val entityId: String? = null,
        val remark: String = "",
    ) : Page

    fun available(state: AppState): Boolean {
        fun role(id: String, showRevoked: Boolean = false) =
            state.chat.friends.any { it.id == id && (showRevoked || it.state != "revoked") }
        val access = state.chat.historyAccess
        fun group(id: String) = id in access
        fun person(id: String) = state.chat.contacts.any { it.id == id && it.visible }
        fun shared(id: String, activeOnly: Boolean = false) =
            access[id]?.let { !activeOnly || it.canSend } == true
        fun roleHistory(id: String) = state.chat.friends.any { it.id == id && it.conversationId in access }
        fun humanHistory(id: String) = state.chat.contacts.any { it.id == id && it.conversationId in access }
        return when (this) {
            is Role -> role(id, showRevoked = fromGroup)
            is RoleRemark -> role(roleId)
            is FriendSettings -> role(roleId)
            is PrivateChat -> roleHistory(roleId)
            is HumanChat -> humanHistory(peerId)
            is HumanProfile -> person(peerId)
            is HumanRemark -> person(peerId)
            is GroupChat -> group(id)
            is GroupInfo -> group(id)
            is GroupMembers -> group(id)
            is SharedChat -> shared(id)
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
private data class Entry(val page: Page, val key: String = UUID.randomUUID().toString()) : Serializable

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
    var stack by rememberSaveable { mutableStateOf<List<Entry>>(arrayListOf(Entry(Page.Home))) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val holder = rememberSaveableStateHolder()
    val memorySearches = remember(navIdentity, state.chat.snapshotEpoch) { mutableMapOf<String, MemorySearchState>() }
    val chatSearches = remember(navIdentity, state.chat.snapshotEpoch) { mutableMapOf<String, ChatSearchState>() }
    val snackbar = remember { SnackbarHostState() }
    val entry = stack.last()
    val page = entry.page

    LaunchedEffect(stack, memorySearches, chatSearches) {
        val entries = stack.map { it.key }.toSet()
        memorySearches.keys.retainAll(entries)
        chatSearches.keys.retainAll(entries)
    }

    fun push(next: Page) {
        stack = ArrayList(stack + Entry(next))
    }
    fun back() {
        if (stack.size <= 1) return
        holder.removeState(stack.last().key)
        stack = ArrayList(stack.dropLast(1))
    }
    fun replace(next: Page, reset: Boolean = false) {
        if (reset) holder.removeState(entry.key)
        val replacement = if (reset) Entry(next) else entry.copy(page = next)
        stack = ArrayList(stack.dropLast(1) + replacement)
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
    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            model.clearError()
        }
    }
    LaunchedEffect(state.initialized, state.identityKey) {
        if (!state.initialized || navIdentity == state.identityKey) return@LaunchedEffect
        stack.forEach { holder.removeState(it.key) }
        navIdentity = state.identityKey
        tab = 0
        stack = arrayListOf(Entry(Page.Home))
    }
    LaunchedEffect(state.accountScope, state.momentDraftExits, navIdentity, stack) {
        val account = state.accountScope ?: return@LaunchedEffect
        if (navIdentity != state.identityKey) return@LaunchedEffect
        val closed = model.completedMomentDraftExits(account)
        val removed = stack.filter { it.page == Page.PublishMoment && it.key in closed }
        if (removed.isNotEmpty()) {
            removed.forEach { holder.removeState(it.key) }
            stack = ArrayList(stack - removed.toSet())
        }
    }
    LaunchedEffect(state.chat.friends, state.chat.groups, state.chat.presets, state.chat.contacts, state.chat.sharedGroups,
        state.chat.conversations.map { it.id to it.state },
    ) {
        if (!state.signedIn || navIdentity != state.identityKey) return@LaunchedEffect
        val prefix = stack.takeWhile { it.page.available(state) }
        stack.drop(prefix.size).forEach { holder.removeState(it.key) }
        val valid = prefix.map { item ->
            val memory = item.page
            if (memory is Page.Memory && memory.source != null &&
                memory.source != "moments" &&
                !state.chat.groups.any { it.id == memory.source } &&
                !state.chat.sharedGroups.any { it.id == memory.source }
            ) item.copy(page = memory.copy(source = null, anchor = null)) else item
        }
        if (stack != valid) stack = ArrayList(valid)
    }
    BackHandler(enabled = stack.size > 1, onBack = ::back)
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
                if (!state.initialized || navIdentity != state.identityKey || !page.available(state)) return@Column
                holder.SaveableStateProvider(entry.key) {
                    when {
                        page == Page.Server -> ServerPage(
                            state = state,
                            save = { address ->
                                model.selectServer(address) { if (stack.last().key == entry.key) back() }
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
                                back = ::back,
                                publish = { push(Page.PublishMoment) },
                                openAuthor = { id ->
                                    push(if (id == state.profile?.id) Page.Profile else Page.Role(id))
                                },
                            )
                            Page.PublishMoment -> PublishMomentPage(
                                state = state,
                                model = model,
                                entryKey = entry.key,
                                back = ::back,
                                saved = {
                                    if (stack.last().key == entry.key) {
                                        holder.removeState(stack[stack.lastIndex - 1].key)
                                        back()
                                    }
                                },
                            )
                            Page.Profile -> ProfilePage(state, model, nickname = { push(Page.Nickname) }, back = ::back)
                            Page.Nickname -> NicknamePage(
                                state = state,
                                save = { value ->
                                    model.nickname(value) { if (stack.last().key == entry.key) back() }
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
                                    model.defaults(prepare, reply) { if (stack.last().key == entry.key) back() }
                                },
                            )
                            Page.Limits -> ActivityLimitsPage(
                                state,
                                save = { value, saved ->
                                    model.activityLimits(value) { if (stack.last().key == entry.key) saved() }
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
                                state, model, back = ::back, open = { push(Page.HumanProfile(it)) },
                                initialAccount = page.account,
                            )
                            Page.ContactRequests -> ContactRequestsPage(
                                state = state,
                                accept = { contact ->
                                    model.acceptContact(checkNotNull(contact.requestId)) {
                                        if (stack.last().key == entry.key) push(Page.HumanProfile(contact.id))
                                    }
                                },
                                find = { push(Page.FindPerson()) },
                                back = ::back,
                            )
                            Page.StoppedContacts -> StoppedContactsPage(state, model, back = ::back)
                            is Page.HumanProfile -> HumanProfilePage(
                                contact = state.chat.contacts.first { it.id == page.peerId },
                                state = state,
                                model = model,
                                back = ::back,
                                chat = { open(Page.HumanChat(page.peerId)) },
                                remark = { push(Page.HumanRemark(page.peerId)) },
                            )
                            is Page.HumanRemark -> {
                                val contact = state.chat.contacts.first { it.id == page.peerId }
                                ContactRemarkPage(contact.remark, busy = state.busy, back = ::back, save = { value ->
                                    model.changeContact(contact, ContactChange.Remark, remark = value) {
                                        if (stack.last().key == entry.key) back()
                                    }
                                })
                            }
                            Page.Presets -> PresetManager(
                                state = state,
                                back = ::back,
                                create = { edit(CharacterEditKind.NewPreset, state.chat.defaults) },
                                edit = { edit(CharacterEditKind.EditPreset, it.config, id = it.id) },
                                delete = model::deletePreset,
                            )
                            is Page.Editor -> CharacterEditor(
                                state = state,
                                mode = page.kind,
                                seed = page.seed,
                                initialRemark = page.remark,
                                back = ::back,
                                save = { config, remark ->
                                    model.saveCharacter(
                                        config = config,
                                        remark = remark,
                                        roleId = page.entityId?.takeIf { page.kind == CharacterEditKind.EditRole },
                                        presetId = page.entityId?.takeIf { page.kind == CharacterEditKind.EditPreset },
                                        requestId = entry.key,
                                        isPreset = page.kind.preset,
                                    ) { id ->
                                        if (stack.last().key == entry.key) {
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
                                initial = page.before, busy = state.busy, back = ::back,
                                save = { value ->
                                    model.roleRemark(page.roleId, page.before, value) {
                                        if (stack.last().key == entry.key) back()
                                    }
                                },
                            )
                            is Page.FriendSettings -> {
                                val friend = state.chat.friends.first { it.id == page.roleId }
                                FriendSettings(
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
                            Page.NewGroup -> SelectGroupMembers(state, group = null, back = ::back) { title, roles ->
                                model.createGroup(requestId = entry.key, title = title, roles = roles) { id ->
                                    if (stack.last().key == entry.key) {
                                        back()
                                        back()
                                        push(Page.GroupChat(id))
                                    }
                                }
                            }
                            is Page.NewSharedGroup -> SelectSharedFriends(
                                state = state, group = null, back = ::back,
                                source = state.chat.groups.firstOrNull { it.id == page.source },
                            ) { title, friends, roles ->
                                model.createSharedGroup(entry.key, title, friends, roles) {
                                    if (stack.last().key == entry.key) {
                                        if (page.source == null) {
                                            back()
                                            back()
                                            push(Page.SharedChat(entry.key))
                                        } else replace(Page.SharedChat(entry.key))
                                    }
                                }
                            }
                            is Page.SharedChat -> PagedConversation(
                                state = state,
                                target = ConversationTarget.Shared(state.chat.sharedGroups.first { it.id == page.id }),
                                model = model,
                                anchor = page.anchor,
                                back = ::back,
                                info = { push(Page.SharedInfo(page.id)) },
                                search = { push(Page.Search(conversationId = page.id)) },
                                locate = { push(Page.SharedChat(page.id, it)) },
                                memberProfile = { id, name, role -> push(sharedPerson(page.id, id, name, role)) },
                                latest = { if (stack.last().key == entry.key) replace(page.copy(anchor = null), reset = true) },
                            )
                            is Page.SharedInfo -> SharedGroupSettings(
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
                                state, state.chat.sharedGroups.first { it.id == page.id }, model, back = ::back,
                                profile = { member -> push(sharedPerson(page.id, member.id, member.displayName, member.isRole)) },
                            )
                            is Page.SharedPerson -> SharedPersonPage(
                                state = state, group = state.chat.sharedGroups.first { it.id == page.id },
                                memberId = page.member, name = page.name, role = page.role, model = model, back = ::back,
                                add = { push(Page.FindPerson(it)) },
                                openContact = {
                                    if (stack.last().key == entry.key) replace(Page.HumanProfile(page.member))
                                },
                            )
                            is Page.SharedInvite -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                SelectSharedFriends(state, group, back = ::back) { _, friends, _ ->
                                    model.inviteShared(group, entry.key, friends) { if (stack.last().key == entry.key) back() }
                                }
                            }
                            is Page.SharedRoles -> SharedRolesPage(
                                state = state, group = state.chat.sharedGroups.first { it.id == page.id }, model = model,
                                back = ::back, add = { push(Page.SharedRolePicker(page.id)) },
                                open = { push(Page.SharedRole(page.id, it)) },
                            )
                            is Page.SharedRolePicker -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                SelectSharedRoles(state, group, back = ::back) { roles ->
                                    model.addSharedRoles(group, roles) {
                                        if (stack.last().key == entry.key) back()
                                    }
                                }
                            }
                            is Page.SharedRole -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                SharedRolePage(state, group, group.members.first { it.id == page.roleId }, model, back = ::back)
                            }
                            is Page.SharedEdit -> {
                                val group = state.chat.sharedGroups.first { it.id == page.id }
                                val initial = if (page.field == "title") group.title else
                                    group.members.firstOrNull { it.id == state.profile?.id }?.nickname.orEmpty()
                                SharedGroupEdit(page.field, initial, state.busy, back = ::back) { value ->
                                    model.editShared(group, page.field, value) { if (stack.last().key == entry.key) back() }
                                }
                            }
                            is Page.GroupMembers -> {
                                val group = state.chat.groups.first { it.id == page.id }
                                SelectGroupMembers(
                                    state, group = group, back = ::back,
                                    rename = { role, name -> model.groupNickname(group.id, role, name) },
                                ) { _, roles ->
                                    model.groupMembers(group.id, roles) { if (stack.last().key == entry.key) back() }
                                }
                            }
                            is Page.GroupInfo -> GroupSettings(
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
                                back = ::back,
                                info = { push(Page.GroupInfo(page.id)) },
                                search = { push(Page.Search(conversationId = page.id)) },
                                anchor = page.anchor,
                                locate = { push(page.copy(anchor = it)) },
                                latest = { if (stack.last().key == entry.key) replace(page.copy(anchor = null), reset = true) },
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
                                back = ::back,
                                info = { push(Page.Role(page.roleId)) },
                                search = {
                                    val friend = state.chat.friends.first { it.id == page.roleId }
                                    push(Page.Search(conversationId = friend.conversationId))
                                },
                                anchor = page.anchor,
                                locate = { push(page.copy(anchor = it)) },
                                latest = { if (stack.last().key == entry.key) replace(page.copy(anchor = null), reset = true) },
                            )
                            is Page.HumanChat -> {
                                val contact = state.chat.contacts.first { it.id == page.peerId }
                                PagedConversation(
                                    state = state,
                                    target = ConversationTarget.Human(contact),
                                    model = model,
                                    back = ::back,
                                    info = { open(Page.HumanProfile(page.peerId)) },
                                    search = { push(Page.Search(conversationId = contact.conversationId)) },
                                    anchor = page.anchor,
                                    locate = { push(page.copy(anchor = it)) },
                                    latest = { if (stack.last().key == entry.key) replace(page.copy(anchor = null), reset = true) },
                                )
                            }
                            Page.Server -> Unit
                        }
                    }
                }
            }
        }
    }
}
