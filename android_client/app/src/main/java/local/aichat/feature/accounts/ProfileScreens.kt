package local.aichat.feature.accounts

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.platform.compressedAvatar
import local.aichat.ui.*

@Composable
internal fun ProfilePage(
    state: AppState,
    model: AppViewModel,
    origin: ActionOrigin,
    nickname: () -> Unit,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null)
                model.avatar(origin) { compressedAvatar(resolver = context.contentResolver, uri = uri) }
        }
    Header(title = "个人资料", back = back)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .clickable(enabled = !state.isBusy(ActionTarget.Profile)) { picker.launch("image/*") }
                .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("头像", modifier = Modifier.weight(1f))
        Avatar(profile = state.profile, size = 64)
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = "选择头像",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    HorizontalDivider(thickness = 0.5.dp)
    SettingRow(
        title = "昵称",
        value = state.profile?.nickname.orEmpty(),
        click = if (state.isBusy(ActionTarget.Profile)) null else nickname,
    )
    HorizontalDivider(thickness = 0.5.dp)
    SettingRow(title = "账号", value = state.profile?.username.orEmpty())
    if (state.isBusy(ActionTarget.Profile)) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun NicknamePage(state: AppState, save: (String) -> Unit, back: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(state.profile?.nickname.orEmpty()) }
    Header(title = "昵称", back = back)
    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(24.dp).imePadding()) {
        Field(value = value, change = { value = it.take(64) }, label = "昵称", enabled = !state.isBusy(ActionTarget.Profile))
        Spacer(Modifier.height(24.dp))
        PrimaryButton(
            text = "保存",
            busy = state.isBusy(ActionTarget.Profile),
            enabled = value.isNotBlank(),
            click = { save(value) },
        )
    }
}

@Composable
internal fun SettingsPage(
    state: AppState,
    server: () -> Unit,
    logout: () -> Unit,
    back: () -> Unit,
    defaults: () -> Unit,
    activity: () -> Unit,
    preview: (Boolean) -> Unit,
    notifications: () -> Unit,
    stoppedContacts: () -> Unit,
) {
    Header(title = "设置", back = back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SettingRow(title = "消息通知", click = notifications)
        SwitchRow(
            "消息预览",
            checked = state.alerts.preview,
            enabled = true,
            modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp),
            change = preview,
        )
        Spacer(Modifier.height(10.dp))
        SettingRow(title = "新好友默认模型", click = defaults)
        SettingRow(title = "自主活动额度", click = activity.takeIf { state.chat.activityLimits.has("private") })
        Spacer(Modifier.height(10.dp))
        SettingRow(title = "已停用的联系人", click = stoppedContacts)
        Spacer(Modifier.height(10.dp))
        SettingRow(
            title = "服务器",
            value = Uri.parse(state.address).authority.orEmpty(),
            click = if (state.connectionChangeBlocked) null else server,
        )
        SettingRow(title = "连接状态", value = state.connection.status.label)
        Spacer(Modifier.height(20.dp))
        TextButton(
            onClick = logout,
            enabled = !state.connectionChangeBlocked,
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).height(56.dp),
        ) {
            Text("退出登录", color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
