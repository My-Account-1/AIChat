package local.aichat.feature

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.aichat.app.AccountState
import local.aichat.ui.*

@Composable
internal fun LoginPage(state: AccountState, login: (String, String) -> Unit, server: () -> Unit) {
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(
        modifier =
            Modifier.fillMaxSize()
                .background(Color.White)
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 28.dp)
    ) {
        Spacer(Modifier.height(60.dp))
        Text("登录 AIChat", fontSize = 26.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(40.dp))
        Field(value = username, change = { username = it }, label = "账号", enabled = !state.busy)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("密码") },
            singleLine = true,
            enabled = !state.busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(32.dp))
        PrimaryButton(
            text = "登录",
            busy = state.busy,
            enabled = username.isNotBlank() && password.isNotEmpty() && state.address.isNotBlank(),
            click = {
                login(username, password)
                password = ""
            },
        )
        Spacer(Modifier.height(24.dp))
        TextButton(
            onClick = server,
            enabled = !state.busy,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            Text("服务器设置")
        }
    }
}

@Composable
internal fun ServerPage(state: AccountState, save: (String) -> Unit, back: () -> Unit) {
    var address by rememberSaveable { mutableStateOf(state.address) }
    var submitted by remember { mutableStateOf(false) }
    LaunchedEffect(state.busy) { if (submitted && !state.busy && state.error == null) back() }
    Header(title = "服务器", back = back)
    Column(modifier = Modifier.fillMaxSize().background(Color.White).padding(24.dp).imePadding()) {
        Field(
            value = address,
            change = { address = it },
            label = "服务器地址",
            enabled = !state.busy,
            keyboard = KeyboardType.Uri,
        )
        Spacer(Modifier.height(28.dp))
        PrimaryButton(
            text = "连接",
            busy = state.busy,
            enabled = address.isNotBlank(),
            click = {
                submitted = true
                save(address)
            },
        )
    }
}
