package local.aichat.feature

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.aichat.app.AccountState
import local.aichat.ui.*
import local.aichat.ui.ChatGreen

@Composable
internal fun TabBar(tab: Int, select: (Int) -> Unit) {
    val labels = listOf("消息", "联系人", "发现", "我")
    val icons =
        listOf(
            Icons.Outlined.ChatBubbleOutline,
            Icons.Outlined.Contacts,
            Icons.Outlined.Explore,
            Icons.Outlined.PersonOutline,
        )
    NavigationBar(containerColor = Color(0xFFF7F7F7), tonalElevation = 0.dp) {
        labels.forEachIndexed { index, label ->
            NavigationBarItem(
                selected = tab == index,
                onClick = { select(index) },
                icon = { Icon(imageVector = icons[index], contentDescription = null) },
                label = { Text(label, fontSize = 11.sp) },
                colors =
                    NavigationBarItemDefaults.colors(
                        selectedIconColor = ChatGreen,
                        selectedTextColor = ChatGreen,
                        indicatorColor = Color.Transparent,
                        unselectedIconColor = Color(0xFF262626),
                        unselectedTextColor = Color(0xFF262626),
                    ),
            )
        }
    }
}

@Composable
internal fun HomePage(state: AccountState, tab: Int, profile: () -> Unit, settings: () -> Unit) {
    val titles = listOf("消息", "联系人", "发现", "我")
    Header(title = titles[tab])
    when (tab) {
        0,
        1 ->
            Box(
                modifier = Modifier.fillMaxSize().background(Color.White),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (tab == 0) "还没有消息" else "还没有联系人",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 15.sp,
                )
            }
        2 -> SettingRow(title = "朋友圈", icon = Icons.Outlined.CameraAlt)
        3 -> {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(Color.White)
                        .clickable(onClick = profile)
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(profile = state.profile, size = 64)
                Column(modifier = Modifier.weight(1f).padding(horizontal = 18.dp)) {
                    Text(
                        state.profile?.nickname.orEmpty(),
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "账号：${state.profile?.username.orEmpty()}",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = "个人资料",
                    tint = Color.Gray,
                )
            }
            Spacer(Modifier.height(12.dp))
            SettingRow(title = "设置", icon = Icons.Outlined.Settings, click = settings)
        }
    }
}
