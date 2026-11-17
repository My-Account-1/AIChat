package local.aichat.feature

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import local.aichat.app.AccountViewModel
import local.aichat.ui.*
import local.aichat.ui.ChatTheme
import local.aichat.ui.PageGray

@Composable
fun AccountApp(model: AccountViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var route by rememberSaveable { mutableStateOf("home") }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            model.clearError()
        }
    }
    LaunchedEffect(state.signedIn) { if (!state.signedIn && route != "server") route = "home" }
    BackHandler(enabled = route != "home") {
        route = if (route == "nickname") "profile" else "home"
    }
    ChatTheme {
        Scaffold(
            containerColor = PageGray,
            snackbarHost = { SnackbarHost(hostState = snackbar) },
            bottomBar = {
                if (state.signedIn && route == "home") TabBar(tab = tab, select = { tab = it })
            },
        ) { padding ->
            Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                when {
                    route == "server" ->
                        ServerPage(
                            state = state,
                            save = { model.selectServer(it) },
                            back = { route = "home" },
                        )
                    !state.signedIn ->
                        LoginPage(
                            state = state,
                            login = model::login,
                            server = { route = "server" },
                        )
                    route == "profile" ->
                        ProfilePage(
                            state = state,
                            model = model,
                            nickname = { route = "nickname" },
                            back = { route = "home" },
                        )
                    route == "nickname" ->
                        NicknamePage(
                            state = state,
                            save = model::nickname,
                            back = { route = "profile" },
                        )
                    route == "settings" ->
                        SettingsPage(
                            state = state,
                            server = { route = "server" },
                            logout = model::logout,
                            back = { route = "home" },
                        )
                    else ->
                        HomePage(
                            state = state,
                            tab = tab,
                            profile = { route = "profile" },
                            settings = { route = "settings" },
                        )
                }
            }
        }
    }
}
