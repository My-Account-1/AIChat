package local.aichat.feature.moments

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.UUID
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.Friend
import local.aichat.data.MediaAsset
import local.aichat.data.MomentPerson
import local.aichat.data.MomentPost
import local.aichat.feature.chat.ChatAssetImage
import local.aichat.feature.chat.ImagePreview
import local.aichat.ui.Avatar
import local.aichat.ui.Header
import local.aichat.ui.messageTime

@Composable
internal fun MomentsPage(
    state: AppState,
    model: AppViewModel,
    back: () -> Unit,
    publish: () -> Unit,
) {
    var commentPost by rememberSaveable { mutableStateOf<String?>(null) }
    var replyTo by rememberSaveable { mutableStateOf<String?>(null) }
    var previewId by rememberSaveable { mutableStateOf<String?>(null) }
    val friends = remember(state.chat.friends) { state.chat.friends.associateBy(Friend::id) }
    fun personName(person: MomentPerson): String =
        friends[person.id]?.displayName
            ?: state.profile?.takeIf { it.id == person.id }?.nickname
            ?: person.name

    Header(title = "朋友圈", back = back) {
        IconButton(onClick = publish) { Icon(Icons.Outlined.CameraAlt, "发布动态") }
    }
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        if (state.chat.moments.isEmpty()) {
            item {
                Text(
                    "暂无动态",
                    modifier = Modifier.padding(22.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(state.chat.moments, key = MomentPost::id) { post ->
            MomentCard(
                post = post,
                authorName = ::personName,
                avatar = if (post.author.id == state.profile?.id) state.profile.avatar
                         else friends[post.author.id]?.avatar,
                model = model,
                enabled = !state.busy,
                mentionName = { friends[it]?.takeIf { friend -> friend.state == "active" }?.displayName },
                preview = { previewId = it.id },
                comment = { id ->
                    replyTo = id
                    commentPost = post.id
                },
            )
            HorizontalDivider()
        }
    }
    val post = state.chat.moments.firstOrNull { it.id == commentPost }
    val parent = post?.comments?.firstOrNull { it.id == replyTo }
    if (post != null && (replyTo == null || parent != null)) {
        CommentDialog(
            target = parent?.let { personName(it.author) },
            friends = state.chat.friends.filter {
                it.state == "active" && (post.audience == null || it.id in post.audience)
            },
            busy = state.busy,
            close = { commentPost = null },
            send = { id, text, mentions ->
                model.momentComment(post.id, id, text, parent?.id, mentions) { commentPost = null }
            },
        )
    }
    state.chat.moments.asSequence().flatMap { it.images.asSequence() }
        .firstOrNull { it.id == previewId }?.let { asset ->
            ImagePreview(asset = asset, model = model, dismiss = { previewId = null })
        }
}

@Composable
private fun MomentCard(
    post: MomentPost,
    authorName: (MomentPerson) -> String,
    avatar: String?,
    model: AppViewModel,
    enabled: Boolean,
    mentionName: (String) -> String?,
    preview: (MediaAsset) -> Unit,
    comment: (String?) -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp, top = 18.dp, bottom = 12.dp)) {
        Avatar(size = 40, imageData = avatar, description = null)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(authorName(post.author), fontWeight = FontWeight.SemiBold)
            if (post.text.isNotEmpty()) {
                Text(post.text, Modifier.padding(top = 5.dp), style = MaterialTheme.typography.bodyLarge)
            }
            if (post.images.isNotEmpty()) {
                Spacer(Modifier.height(9.dp))
                for (row in post.images.chunked(3)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        row.forEach { asset ->
                            Box(
                                Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(4.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable(onClickLabel = "查看图片") { preview(asset) },
                            ) {
                                ChatAssetImage(asset = asset, model = model, modifier = Modifier.fillMaxSize(), bound = 420)
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                    Spacer(Modifier.height(5.dp))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    messageTime(post.createdAt, includeTime = true),
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (post.audience != null) {
                    Text("指定好友", style = MaterialTheme.typography.bodySmall)
                }
                IconButton(onClick = { model.momentLike(post.id, !post.liked) }, enabled = enabled) {
                    Icon(
                        if (post.liked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                        if (post.liked) "取消点赞" else "点赞",
                        tint = if (post.liked) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    )
                }
                IconButton(onClick = { comment(null) }, enabled = enabled) {
                    Icon(Icons.Outlined.ChatBubbleOutline, "评论")
                }
            }
            if (post.likes.isNotEmpty() || post.comments.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    if (post.likes.isNotEmpty()) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Icon(Icons.Outlined.FavoriteBorder, "${post.likes.size} 人点赞", Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                post.likes.joinToString("、", transform = authorName),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    val comments = post.comments.associateBy { it.id }
                    for (row in post.comments) {
                        val target = row.replyTo?.let { comments.getValue(it).author }
                        val author = authorName(row.author)
                        val who = target?.let { "$author 回复 ${authorName(it)}" } ?: author
                        val mentions = row.mentioned.mapNotNull(mentionName).joinToString(" ") { "@$it" }
                        Text(
                            "$who：" + listOf(mentions, row.text).filter(String::isNotBlank).joinToString(" "),
                            Modifier.fillMaxWidth().clickable(onClickLabel = "回复评论", enabled = enabled) { comment(row.id) }
                                .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CommentDialog(
    target: String?,
    friends: List<Friend>,
    busy: Boolean,
    close: () -> Unit,
    send: (String, String, Set<String>) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var selection by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var pick by rememberSaveable { mutableStateOf(false) }
    var id by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    if (pick) {
        MomentPeopleDialog(
            title = "提及好友", friends = friends, initial = selection, dismiss = { pick = false },
            confirm = { selection = it; id = UUID.randomUUID().toString(); pick = false },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(target?.let { "回复 $it" } ?: "评论") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(4000); id = UUID.randomUUID().toString() },
                    label = { Text("评论内容") },
                    enabled = !busy,
                    minLines = 2,
                    maxLines = 5,
                )
                if (friends.isNotEmpty()) TextButton(onClick = { pick = true }, enabled = !busy) {
                    Text(friends.filter { it.id in selection }.joinToString(" ") { "@${it.displayName}" }.ifEmpty { "提及好友" })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { send(id, text.trim(), selection.intersect(friends.map(Friend::id).toSet())) },
                enabled = !busy && text.isNotBlank(),
            ) { Text("发送") }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("取消") } },
    )
}
