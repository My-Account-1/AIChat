package local.aichat.feature.accounts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.aichat.app.AppState
import local.aichat.ui.*

@Composable
internal fun LoginPage(state: AppState, login: (String, String) -> Unit, server: () -> Unit) {
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(
        modifier =
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 28.dp)
    ) {
        Spacer(Modifier.height(54.dp))
        Text("登录 AIChat", fontSize = 26.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(40.dp))
        if (state.address.isBlank()) {
            PrimaryButton(
                text = "连接服务器",
                busy = state.connectionChangeBlocked,
                enabled = true,
                click = server,
            )
            return@Column
        }
        Field(value = username, change = { username = it }, label = "账号", enabled = !state.connectionChangeBlocked)
        Spacer(Modifier.height(16.dp))
        TextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("密码") },
            singleLine = true,
            enabled = !state.connectionChangeBlocked,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            colors = accountFieldColors(),
        )
        Spacer(Modifier.height(32.dp))
        PrimaryButton(
            text = "登录",
            busy = state.connectionChangeBlocked,
            enabled = username.isNotBlank() && password.isNotEmpty(),
            click = {
                login(username, password)
                password = ""
            },
        )
        Spacer(Modifier.height(24.dp))
        TextButton(
            onClick = server,
            enabled = !state.connectionChangeBlocked,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            Text("服务器设置")
        }
    }
}

@Composable
internal fun ServerPage(state: AppState, save: (String) -> Unit, back: () -> Unit) {
    var address by rememberSaveable { mutableStateOf(state.address) }
    Header(title = "服务器", back = back)
    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(24.dp).imePadding()) {
        Field(
            value = address,
            change = { address = it },
            label = "服务器地址",
            enabled = !state.connectionChangeBlocked,
            keyboard = KeyboardType.Uri,
        )
        Spacer(Modifier.height(28.dp))
        PrimaryButton(
            text = "连接",
            busy = state.connectionChangeBlocked,
            enabled = address.isNotBlank(),
            click = { save(address) },
        )
    }
}
