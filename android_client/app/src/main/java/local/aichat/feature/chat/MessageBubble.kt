package local.aichat.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.aichat.data.ChatMessage
import local.aichat.data.Profile
import local.aichat.ui.Avatar

@Composable
internal fun MessageRow(
    owner: Profile?,
    senderAvatar: String?,
    sender: String,
    showSender: Boolean,
    message: ChatMessage,
    connected: Boolean,
    nudgeName: String?,
    reference: String?,
    onReference: (() -> Unit)?,
    actions: (() -> Unit)?,
    profile: (() -> Unit)?,
    nudgeActor: (() -> Unit)?,
    mentionActor: (() -> Unit)?,
    retry: (() -> Unit)?,
    attachment: (@Composable () -> Unit)? = null,
) {
    val own = message.senderId == owner?.id
    val bubbleActions =
        if (actions == null) Modifier
        else Modifier.combinedClickable(onClick = {}, onLongClick = actions)
    if (nudgeName != null) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${if (own) "你" else sender}拍了拍$nudgeName",
                modifier = bubbleActions,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
            if (message.status == "failed" && retry != null) TextButton(onClick = retry) { Text("重试") }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 6.dp),
        horizontalArrangement = if (own) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!own) {
            Box(
                if (profile == null && nudgeActor == null && mentionActor == null) Modifier
                else
                    Modifier.combinedClickable(
                        onClickLabel = "查看${sender}资料".takeIf { profile != null },
                        onClick = profile ?: {},
                        onDoubleClick = nudgeActor,
                        onLongClickLabel = "提及$sender",
                        onLongClick = mentionActor,
                    )
            ) {
                Avatar(size = 40, imageData = senderAvatar, description = "${sender}头像")
            }
            Spacer(Modifier.width(11.dp))
        }
        if (own && message.status != "sent") {
            Box(Modifier.width(36.dp).heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
                if (message.status == "failed" && retry != null)
                    IconButton(onClick = retry) {
                        Icon(
                            Icons.Outlined.ErrorOutline,
                            contentDescription = if (message.originalDraft == null) "发送失败，点击重试" else "发送失败，查看操作",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                else if (message.status == "pending") {
                    if (connected) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 1.5.dp)
                    else Icon(Icons.Outlined.Schedule, "等待网络", Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Column(
            Modifier.weight(1f, fill = false).widthIn(max = 290.dp),
            horizontalAlignment = if (own) Alignment.End else Alignment.Start,
        ) {
            if (!own && showSender) {
                Text(
                    sender,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
            }
            val picture =
                message.links.asset?.kind in setOf("image", "sticker") && message.text.isBlank()
            val fill = if (own && message.links.asset?.kind != "file") MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
            val background =
                if (picture) Modifier
                else
                    Modifier.drawBehind {
                            val edge = if (own) size.width else 0f
                            val tip = edge + (if (own) 1 else -1) * 5.dp.toPx()
                            val tail =
                                Path().apply {
                                    moveTo(edge, 11.dp.toPx())
                                    lineTo(tip, 15.dp.toPx())
                                    lineTo(edge, 19.dp.toPx())
                                    close()
                                }
                            drawPath(tail, fill)
                        }
                        .background(fill, RoundedCornerShape(7.dp))
                        .padding(horizontal = 11.dp, vertical = 9.dp)
            Column(bubbleActions.then(background)) {
                if (attachment != null) attachment()
                if (message.text.isNotBlank()) {
                    if (attachment != null) Spacer(Modifier.height(5.dp))
                    Text(message.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
            if (reference != null) {
                Text(
                    reference,
                    Modifier.padding(top = 3.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(6.dp))
                        .then(
                            if (onReference == null) Modifier
                            else Modifier.clickable(onClick = onReference)
                        )
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (own) {
            Spacer(Modifier.width(11.dp))
            Avatar(profile = owner, size = 40)
        }
    }
}
