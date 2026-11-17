package local.aichat.feature

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.ChatMessage
import local.aichat.data.Friend
import local.aichat.ui.*

internal fun shortTime(value: String): String =
    OffsetDateTime.parse(value)
        .atZoneSameInstant(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("HH:mm"))

internal fun shortDate(value: String): String =
    OffsetDateTime.parse(value)
        .atZoneSameInstant(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))

@Composable
internal fun ConversationPage(
    state: AppState,
    friend: Friend,
    model: AppViewModel,
    back: () -> Unit,
    profile: () -> Unit,
) {
    val conversationId = friend.conversationId
    var text by
        rememberSaveable(state.identityKey, conversationId) {
            mutableStateOf(state.chat.drafts[conversationId].orEmpty())
        }
    val messages = state.chat.messages.filter { it.conversationId == conversationId }
    val outbox = state.chat.outbox.filter { it.conversationId == conversationId }
    val displayed = (messages + outbox).reversed()
    val list = rememberLazyListState()
    val bottomVisible by remember { derivedStateOf { list.firstVisibleItemIndex == 0 } }
    val summary = state.chat.conversations.firstOrNull { it.id == conversationId }
    val latest = messages.lastOrNull()?.seq ?: 0L
    LaunchedEffect(displayed.firstOrNull()?.id) {
        if (list.firstVisibleItemIndex < 3) list.scrollToItem(0)
    }
    LaunchedEffect(latest, bottomVisible, summary?.readSeq) {
        if (bottomVisible && latest > (summary?.readSeq ?: 0))
            model.markRead(conversationId, latest)
    }
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
        }
        Column(Modifier.weight(1f)) {
            Text(friend.displayName, fontSize = 18.sp)
            if (conversationId in state.typing && friend.state == "active")
                Text(
                    "对方正在输入…",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
        IconButton(onClick = profile) {
            Icon(Icons.Outlined.PersonOutline, contentDescription = "好友资料")
        }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        if (friend.state == "inactive") {
            Row(
                Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "已停用联系",
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { model.contact(friend.id, true) }, enabled = !state.busy) {
                    Text("取消停用")
                }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            reverseLayout = true,
            state = list,
            contentPadding = PaddingValues(vertical = 16.dp),
        ) {
            itemsIndexed(displayed, key = { _, message -> message.id }) { index, message ->
                val older = displayed.getOrNull(index + 1)
                val timestamp =
                    older == null ||
                        java.time.Duration.between(
                                OffsetDateTime.parse(older.createdAt),
                                OffsetDateTime.parse(message.createdAt),
                            )
                            .toMinutes() >= 5
                if (timestamp)
                    Box(
                        Modifier.fillMaxWidth().padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            shortTime(message.createdAt),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                        )
                    }
                MessageRow(
                    state = state,
                    friend = friend,
                    message = message,
                    retry = { model.retryMessage(message.id) },
                )
            }
        }
        summary?.replyError?.let { error ->
            Row(
                Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    error,
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                )
                TextButton(
                    onClick = { model.retryReply(conversationId) },
                    enabled = friend.state == "active" && !state.busy,
                ) {
                    Text("重试")
                }
            }
        }
        Row(
            Modifier.fillMaxWidth()
                .background(Color(0xFFF7F7F7))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it.take(8000)
                    model.draft(conversationId, text)
                },
                enabled = friend.state == "active",
                modifier = Modifier.weight(1f),
                maxLines = 5,
                shape = RoundedCornerShape(6.dp),
                colors =
                    OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = Color.Transparent,
                        focusedBorderColor = Color.Transparent,
                        unfocusedContainerColor = Color.White,
                        focusedContainerColor = Color.White,
                    ),
            )
            Spacer(Modifier.width(10.dp))
            Button(
                onClick = {
                    val value = text
                    text = ""
                    model.send(conversationId, value)
                },
                enabled = text.isNotBlank() && friend.state == "active",
                modifier = Modifier.height(52.dp),
                shape = RoundedCornerShape(6.dp),
            ) {
                Text("发送")
            }
        }
    }
}

@Composable
private fun MessageRow(state: AppState, friend: Friend, message: ChatMessage, retry: () -> Unit) {
    val own = message.senderKind == "user"
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = if (own) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!own) {
            Avatar(size = 38, imageData = friend.avatar)
            Spacer(Modifier.width(10.dp))
        }
        if (own && message.status != "sent") {
            Box(Modifier.width(36.dp).heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
                if (message.status == "failed")
                    IconButton(onClick = retry) {
                        Icon(
                            Icons.Outlined.ErrorOutline,
                            contentDescription = "发送失败，点击重试",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                else CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 1.5.dp)
            }
        }
        Box(
            Modifier.weight(1f, fill = false)
                .widthIn(max = 264.dp)
                .background(if (own) Color(0xFF95EC69) else Color.White, RoundedCornerShape(5.dp))
                .padding(horizontal = 14.dp, vertical = 11.dp)
        ) {
            Text(message.text, fontSize = 16.sp)
        }
        if (own) {
            Spacer(Modifier.width(10.dp))
            Avatar(profile = state.profile, size = 38)
        }
    }
}
