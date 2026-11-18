package local.aichat.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import local.aichat.feature.HomePage
import local.aichat.feature.TabBar
import local.aichat.feature.accounts.*
import local.aichat.feature.characters.*
import local.aichat.feature.chat.ConversationPage
import local.aichat.feature.chat.ConversationTarget
import local.aichat.feature.groups.CommonGroups
import local.aichat.feature.groups.GroupSettings
import local.aichat.feature.groups.SelectGroupMembers
import local.aichat.feature.memory.MemoryScreen
import local.aichat.ui.*
import org.json.JSONObject

/** 导航只保存页面标识，资料和消息来自应用状态。 */
@Composable
internal fun AppNavigation(model: AppViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var navigationIdentity by rememberSaveable { mutableStateOf(state.identityKey) }
    var route by rememberSaveable { mutableStateOf("home") }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selectedFriend by rememberSaveable { mutableStateOf<String?>(null) }
    var friendReturn by rememberSaveable { mutableStateOf("home") }
    var chatReturn by rememberSaveable { mutableStateOf("home") }
    var memoryAnchor by rememberSaveable { mutableStateOf<String?>(null) }
    var memoryConversation by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedGroup by rememberSaveable { mutableStateOf<String?>(null) }
    var groupReturn by rememberSaveable { mutableStateOf("home") }
    var serverReturn by rememberSaveable { mutableStateOf("home") }
    var editorMode by rememberSaveable { mutableStateOf("new_role") }
    var editorId by rememberSaveable { mutableStateOf<String?>(null) }
    var editorSeed by rememberSaveable { mutableStateOf("{}") }
    var editorRemark by rememberSaveable { mutableStateOf("") }
    val friend = state.chat.friends.firstOrNull { it.id == selectedFriend }
    val group = state.chat.groups.firstOrNull { it.id == selectedGroup }
    val memoryGroup = state.chat.groups.firstOrNull { it.id == memoryConversation }
    val snackbar = remember { SnackbarHostState() }

    fun edit(mode: String, id: String?, config: JSONObject, remark: String = "") {
        editorMode = mode
        editorId = id
        editorSeed = config.toString()
        editorRemark = remark
        route = "editor"
    }
    fun back() {
        route =
            when (route) {
                "nickname" -> "profile"
                "friend" -> friendReturn
                "chat" -> chatReturn
                "group_chat" -> groupReturn
                "group_settings" -> "group_chat"
                "group_members" -> "group_settings"
                "common_groups" -> "friend"
                "memory" -> {
                    memoryAnchor = null
                    memoryConversation = null
                    chatReturn = "home"
                    "friend"
                }
                "server" -> serverReturn
                "defaults", "activity_limits" -> "settings"
                "editor" ->
                    when (editorMode) {
                        "edit_role" -> "friend"
                        "new_role" -> "choose"
                        else -> "presets"
                    }
                else -> "home"
            }
    }
    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            model.clearError()
        }
    }
    LaunchedEffect(state.initialized, state.identityKey) {
        if (!state.initialized || navigationIdentity == state.identityKey) return@LaunchedEffect
        navigationIdentity = state.identityKey
        route = "home"
        selectedFriend = null
        friendReturn = "home"
        chatReturn = "home"
        memoryAnchor = null
        memoryConversation = null
        selectedGroup = null
        groupReturn = "home"
        serverReturn = "home"
        tab = 0
    }
    LaunchedEffect(friend?.state) {
        if (
            friend?.state == "revoked" &&
                route in listOf("friend", "chat", "editor", "memory") &&
                !(route == "friend" && friendReturn in listOf("group_chat", "group_settings"))
        )
            route = "home"
    }
    LaunchedEffect(group?.state) {
        if (
            group?.state == "dissolved" &&
                route in listOf("group_chat", "group_settings", "group_members")
        )
            route = "home"
    }
    LaunchedEffect(memoryGroup?.state) {
        if (memoryGroup?.state == "dissolved") {
            memoryAnchor = null
            memoryConversation = null
        }
    }
    BackHandler(enabled = route != "home") { back() }
    ChatTheme {
        Scaffold(
            containerColor = PageGray,
            snackbarHost = { SnackbarHost(hostState = snackbar) },
            bottomBar = {
                if (state.signedIn && route == "home")
                    TabBar(
                        tab = tab,
                        select = { tab = it },
                        totalUnread =
                            state.chat.conversations
                                .filter { it.state !in listOf("revoked", "dissolved") }
                                .sumOf { it.unread },
                    )
            },
        ) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            ) {
                when {
                    !state.initialized -> Unit
                    route == "server" ->
                        ServerPage(state, save = model::selectServer, back = { back() })
                    !state.signedIn ->
                        LoginPage(state, login = model::login, server = { route = "server" })
                    route == "profile" ->
                        ProfilePage(
                            state,
                            model,
                            nickname = { route = "nickname" },
                            back = { route = "home" },
                        )
                    route == "nickname" ->
                        NicknamePage(state, save = model::nickname, back = { route = "profile" })
                    route == "settings" ->
                        SettingsPage(
                            state,
                            server = {
                                serverReturn = "settings"
                                route = "server"
                            },
                            logout = model::logout,
                            back = { route = "home" },
                            defaults = { route = "defaults" },
                            activity = { route = "activity_limits" },
                        )
                    route == "activity_limits" ->
                        ActivityLimitsPage(state, save = model::activityLimits, back = { back() })
                    route == "choose" ->
                        PresetChooser(
                            state,
                            back = { route = "home" },
                            choose = { config ->
                                edit(
                                    "new_role",
                                    null,
                                    config
                                        ?: JSONObject()
                                            .put(
                                                "prepare_model",
                                                state.chat.defaults.optString("prepare_model"),
                                            )
                                            .put(
                                                "reply_model",
                                                state.chat.defaults.optString("reply_model"),
                                            ),
                                )
                            },
                        )
                    route == "presets" ->
                        PresetManager(
                            state,
                            back = { route = "home" },
                            create = {
                                edit("new_preset", null, JSONObject(state.chat.defaults.toString()))
                            },
                            edit = { preset -> edit("edit_preset", preset.id, preset.config) },
                            delete = model::deletePreset,
                        )
                    route == "editor" ->
                        CharacterEditor(
                            state = state,
                            mode = editorMode,
                            seed = editorSeed,
                            initialRemark = editorRemark,
                            back = { back() },
                            save = { config, remark ->
                                model.saveCharacter(
                                    config,
                                    remark,
                                    if (editorMode == "edit_role") editorId else null,
                                    if (editorMode == "edit_preset") editorId else null,
                                    editorMode.endsWith("preset"),
                                ) { id ->
                                    if (editorMode.endsWith("preset")) route = "presets"
                                    else {
                                        selectedFriend = id
                                        if (editorMode == "new_role") friendReturn = "home"
                                        route = "friend"
                                    }
                                }
                            },
                        )
                    route == "defaults" ->
                        DefaultModelsPage(
                            state,
                            back = { route = "settings" },
                            save = { prepare, reply ->
                                model.defaults(prepare, reply) { route = "settings" }
                            },
                        )
                    route == "friend" && friend != null ->
                        FriendPage(
                            state,
                            friend,
                            model,
                            back = { back() },
                            chat = {
                                chatReturn = "home"
                                route = "chat"
                            },
                            edit = { edit("edit_role", friend.id, friend.config, friend.remark) },
                            memory = {
                                memoryAnchor = null
                                memoryConversation = null
                                route = "memory"
                            },
                            commonGroups = { route = "common_groups" },
                        )
                    route == "common_groups" && friend != null ->
                        CommonGroups(
                            friends = state.chat.friends.associateBy { it.id },
                            account = state.profile,
                            groups =
                                state.chat.groups.filter { item ->
                                    item.state != "dissolved" &&
                                        item.members.any { it.active && it.roleId == friend.id }
                                },
                            back = { back() },
                            open = {
                                selectedGroup = it
                                groupReturn = "common_groups"
                                route = "group_chat"
                            },
                        )
                    route == "group_new" ->
                        SelectGroupMembers(state, group = null, back = { back() }) { title, roles ->
                            model.createGroup(title, roles) { id ->
                                selectedGroup = id
                                groupReturn = "home"
                                route = "group_chat"
                            }
                        }
                    route == "group_members" && group != null ->
                        SelectGroupMembers(state, group = group, back = { back() }) { _, roles ->
                            model.groupMembers(group.id, roles) { route = "group_settings" }
                        }
                    route == "group_settings" && group != null ->
                        GroupSettings(
                            state,
                            group,
                            model,
                            back = { back() },
                            manage = { route = "group_members" },
                            profile = {
                                selectedFriend = it
                                friendReturn = "group_settings"
                                route = "friend"
                            },
                        )
                    route == "group_chat" && group != null ->
                        ConversationPage(
                            state = state,
                            target = ConversationTarget.Group(group),
                            model = model,
                            back = { back() },
                            profile = { route = "group_settings" },
                            initialMessageId = if (groupReturn == "memory") memoryAnchor else null,
                            memberProfile = {
                                selectedFriend = it
                                friendReturn = "group_chat"
                                route = "friend"
                            },
                        )
                    route == "memory" && friend != null ->
                        MemoryScreen(
                            friend = friend,
                            anchorId = memoryAnchor,
                            conversationId = memoryConversation,
                            model = model,
                            back = { back() },
                            select = { memoryAnchor = it },
                            selectSource = {
                                memoryAnchor = null
                                memoryConversation = it
                            },
                            openChat = {
                                val source = memoryConversation
                                if (source != null && source != friend.conversationId) {
                                    selectedGroup = source
                                    groupReturn = "memory"
                                    route = "group_chat"
                                } else {
                                    chatReturn = "memory"
                                    route = "chat"
                                }
                            },
                        )
                    route == "chat" && friend != null ->
                        ConversationPage(
                            state,
                            ConversationTarget.Direct(friend),
                            model,
                            back = { back() },
                            profile = {
                                friendReturn = "chat"
                                route = "friend"
                            },
                            initialMessageId = if (chatReturn == "memory") memoryAnchor else null,
                        )
                    else ->
                        HomePage(
                            state,
                            tab,
                            profile = { route = "profile" },
                            settings = { route = "settings" },
                            add = { route = "choose" },
                            presets = { route = "presets" },
                            open = { id, chatting ->
                                selectedFriend = id
                                friendReturn = "home"
                                chatReturn = "home"
                                route = if (chatting) "chat" else "friend"
                            },
                            createGroup = { route = "group_new" },
                            openGroup = {
                                selectedGroup = it
                                groupReturn = "home"
                                route = "group_chat"
                            },
                        )
                }
            }
        }
    }
}
