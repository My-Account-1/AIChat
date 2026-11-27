package local.aichat.feature.moments

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.filter
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.imageAssets
import local.aichat.app.momentCommentTargetKey
import local.aichat.data.Friend
import local.aichat.data.MediaAsset
import local.aichat.data.MomentPerson
import local.aichat.data.MomentPost
import local.aichat.ui.AssetImage
import local.aichat.ui.ImagePreview
import local.aichat.ui.Avatar
import local.aichat.ui.Header
import local.aichat.ui.messageTime

@Composable
internal fun MomentsPage(
    state: AppState,
    model: AppViewModel,
    origin: ActionOrigin,
    back: () -> Unit,
    publish: () -> Unit,
    openAuthor: (String) -> Unit,
) {
    val account = state.accountScope ?: return
    val feed = state.chat.momentFeed
    val loading = rememberMomentFeedLoading(account, state.chat.snapshotEpoch, feed, state.connected, model)
    val commentDrafts = rememberSaveableStateHolder()
    var actionPost by remember { mutableStateOf<String?>(null) }
    var commentPost by rememberSaveable { mutableStateOf<String?>(null) }
    var replyTo by rememberSaveable { mutableStateOf<String?>(null) }
    var keepOpenAfterCleanup by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDraftRemovals by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var previewPost by rememberSaveable { mutableStateOf<String?>(null) }
    var previewId by rememberSaveable { mutableStateOf<String?>(null) }
    val friends = remember(state.chat.friends) { state.chat.friends.associateBy(Friend::id) }
    val profile = checkNotNull(state.profile)
    fun personName(person: MomentPerson): String = when (person.id) {
        profile.id -> profile.nickname
        else -> friends[person.id]?.displayName ?: person.name
    }

    fun closeComment() {
        commentPost = null
        replyTo = null
        keepOpenAfterCleanup = null
    }

    val post = feed.posts.firstOrNull { it.id == commentPost }
    val checkingCommentPost = !feed.loaded || commentPost in feed.refresh
    val parent = post?.comments?.firstOrNull { it.id == replyTo }
    val commentAvailable = post != null && (replyTo == null || parent != null)
    val activeTargetKey = if (post != null && commentAvailable) {
        momentCommentTargetKey(post.id, replyTo)
    } else {
        null
    }
    LaunchedEffect(activeTargetKey, pendingDraftRemovals) {
        // SaveableStateProvider 卸载后再移除目标键，确保底层 savedStates 彻底清掉旧草稿。
        val removable = pendingDraftRemovals.filter { it != activeTargetKey }
        if (removable.isNotEmpty()) {
            removable.forEach(commentDrafts::removeState)
            pendingDraftRemovals = ArrayList(pendingDraftRemovals.filterNot { it in removable })
        }
    }
    LaunchedEffect(commentPost, commentAvailable, checkingCommentPost) {
        if (commentPost != null && !commentAvailable && !checkingCommentPost) {
            closeComment()
            model.showError("这条动态或评论已不可见")
        }
    }
    val selectedActionPost = actionPost
    val visibleActionPost = selectedActionPost?.takeIf { id -> feed.posts.any { it.id == id } }
    LaunchedEffect(selectedActionPost, visibleActionPost) {
        if (selectedActionPost != null && visibleActionPost == null && actionPost == selectedActionPost) {
            actionPost = null
        }
    }
    fun goBack() {
        when {
            visibleActionPost != null -> actionPost = null
            commentPost != null -> closeComment()
            else -> back()
        }
    }
    BackHandler(enabled = commentPost != null || visibleActionPost != null) { goBack() }
    Header(title = "朋友圈", back = ::goBack) {
        IconButton(onClick = publish, enabled = !state.isBusy(ActionTarget.MomentEditor)) {
            Icon(Icons.Outlined.CameraAlt, contentDescription = "发布动态")
        }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        val density = LocalDensity.current
        val ime = WindowInsets.ime
        LazyColumn(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
            item(key = "profile") {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.tertiaryContainer)
                        .clickable(onClickLabel = "个人资料") { openAuthor(profile.id) }
                        .padding(horizontal = 22.dp, vertical = 22.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(profile = profile, size = 48, description = null)
                    Text(
                        profile.nickname,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            items(feed.posts, key = MomentPost::id) { item ->
                MomentCard(
                    post = item,
                    authorName = ::personName,
                    avatar = if (item.author.id == profile.id) profile.avatar else friends[item.author.id]?.avatar,
                    model = model,
                    enabled = !state.isBusy(ActionTarget.Moment(item.id)),
                    replyTo = replyTo.takeIf { commentPost == item.id },
                    keyboardInset = { ime.getBottom(density) },
                    actionsOpen = visibleActionPost == item.id,
                    toggleActions = { actionPost = if (actionPost == item.id) null else item.id },
                    openAuthor = { openAuthor(item.author.id) },
                    preview = {
                        previewPost = item.id
                        previewId = it.id
                    },
                    like = {
                        actionPost = null
                        model.momentLike(origin = origin, account = account, id = item.id, liked = !item.liked)
                    },
                    comment = { id ->
                        val clickedKey = momentCommentTargetKey(item.id, id)
                        if (clickedKey in pendingDraftRemovals && clickedKey != activeTargetKey) {
                            commentDrafts.removeState(clickedKey)
                            pendingDraftRemovals = ArrayList(pendingDraftRemovals - clickedKey)
                        }
                        keepOpenAfterCleanup = clickedKey.takeIf { !state.isBusy(ActionTarget.Moment(item.id)) && it != activeTargetKey }
                        actionPost = null
                        replyTo = id
                        commentPost = item.id
                    },
                )
                HorizontalDivider()
            }
            item(key = "feed-loading") {
                MomentFeedFooter(feed = feed, connected = state.connected, loading = loading)
            }
        }
        if (post != null && commentAvailable) {
            val targetKey = momentCommentTargetKey(post.id, replyTo)
            val confirmedCommentId = state.confirmedMomentComments[targetKey]
                ?.takeIf { state.accountScope === account && it.postId == post.id && it.replyTo == replyTo }
                ?.commentId
            commentDrafts.SaveableStateProvider(targetKey) {
                MomentCommentBar(
                    account = account,
                    limit = state.chat.momentTextLimit ?: Int.MAX_VALUE,
                    postId = post.id,
                    replyTo = parent?.id,
                    authorId = profile.id,
                    comments = post.comments,
                    confirmedCommentId = confirmedCommentId,
                    target = parent?.let { personName(it.author) },
                    friends = state.chat.friends.filter { it.state == "active" },
                    model = model,
                    busy = state.isBusy(ActionTarget.Moment(post.id)),
                    onConfirmed = { confirmedId ->
                        model.consumeConfirmedMomentComment(account, targetKey, confirmedId)
                        if (keepOpenAfterCleanup == targetKey) {
                            keepOpenAfterCleanup = null
                        } else {
                            commentDrafts.removeState(targetKey)
                            if (targetKey !in pendingDraftRemovals) {
                                pendingDraftRemovals = ArrayList(pendingDraftRemovals + targetKey)
                            }
                            closeComment()
                        }
                    },
                    onStaleConfirmation = { staleId ->
                        model.consumeConfirmedMomentComment(account, targetKey, staleId)
                        if (keepOpenAfterCleanup == targetKey) keepOpenAfterCleanup = null
                    },
                    send = { id, text, mentions ->
                        keepOpenAfterCleanup = null
                        model.momentComment(
                            origin = origin,
                            account = account,
                            postId = post.id,
                            id = id,
                            text = text,
                            replyTo = parent?.id,
                            mentions = mentions,
                        )
                    },
                )
            }
        }
    }
    val gallery = feed.posts.firstOrNull { it.id == previewPost }?.images
    val checkingPreview = !feed.loaded || previewPost in feed.refresh
    LaunchedEffect(previewPost, gallery, checkingPreview) {
        if (previewPost != null && gallery == null && !checkingPreview) {
            previewPost = null
            previewId = null
        }
    }
    if (gallery != null) {
        val selected = gallery.first { it.id == previewId }
        ImagePreview(
            asset = selected,
            images = model.imageAssets(),
            gallery = gallery,
            dismiss = {
                previewPost = null
                previewId = null
            },
        )
    }
}

@Composable
private fun MomentCard(
    post: MomentPost,
    authorName: (MomentPerson) -> String,
    avatar: String?,
    model: AppViewModel,
    enabled: Boolean,
    replyTo: String?,
    keyboardInset: () -> Int,
    actionsOpen: Boolean,
    toggleActions: () -> Unit,
    openAuthor: () -> Unit,
    preview: (MediaAsset) -> Unit,
    like: () -> Unit,
    comment: (String?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(8.dp))
                .clickable(onClickLabel = "查看资料", onClick = openAuthor),
            contentAlignment = Alignment.TopStart,
        ) {
            Avatar(size = 42, imageData = avatar, description = null)
        }
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(authorName(post.author), color = colors.tertiary, fontWeight = FontWeight.SemiBold)
            if (post.text.isNotEmpty()) {
                Text(post.text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyLarge)
            }
            if (post.images.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                MomentPhotos(assets = post.images, model = model, preview = preview)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        messageTime(post.createdAt, includeTime = true),
                        modifier = if (actionsOpen) Modifier.weight(1f, fill = false) else Modifier,
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (post.audience != null) {
                        Icon(Icons.Outlined.Lock, contentDescription = "指定好友可见",
                            modifier = Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                    }
                }
                MomentActions(
                    liked = post.liked,
                    enabled = enabled,
                    expanded = actionsOpen,
                    toggle = toggleActions,
                    like = like,
                    comment = { comment(null) },
                )
            }
            if (post.likes.isNotEmpty() || post.comments.isNotEmpty()) {
                MomentInteractions(post, authorName, enabled, replyTo, keyboardInset, comment)
            }
        }
    }
}

@Composable
private fun MomentActions(
    liked: Boolean,
    enabled: Boolean,
    expanded: Boolean,
    toggle: () -> Unit,
    like: () -> Unit,
    comment: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (expanded) {
        Surface(shape = RoundedCornerShape(7.dp), color = colors.inverseSurface, contentColor = colors.inverseOnSurface) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val buttonColors = ButtonDefaults.textButtonColors(contentColor = colors.inverseOnSurface)
                TextButton(
                    onClick = like,
                    enabled = enabled,
                    colors = buttonColors,
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(if (liked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder, null, Modifier.size(19.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(if (liked) "取消点赞" else "点赞", maxLines = 1)
                }
                TextButton(
                    onClick = comment,
                    enabled = enabled,
                    colors = buttonColors,
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(19.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("评论", maxLines = 1)
                }
            }
        }
    }
    IconButton(onClick = toggle, enabled = enabled) {
        Box(
            Modifier.size(width = 36.dp, height = 27.dp)
                .background(colors.surfaceContainerHigh, RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.MoreHoriz, "动态操作", tint = colors.tertiary)
        }
    }
}

@Composable
private fun MomentInteractions(
    post: MomentPost,
    authorName: (MomentPerson) -> String,
    enabled: Boolean,
    replyTo: String?,
    keyboardInset: () -> Int,
    comment: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val commentAnchor = remember { BringIntoViewRequester() }
    LaunchedEffect(replyTo) {
        if (replyTo == null) return@LaunchedEffect
        snapshotFlow { keyboardInset() }.filter { it > 0 }.collect {
            commentAnchor.bringIntoView()
        }
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(colors.surfaceContainer)) {
        if (post.likes.isNotEmpty()) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                Icon(Icons.Outlined.FavoriteBorder, "${post.likes.size} 人点赞", Modifier.size(17.dp), tint = colors.tertiary)
                Spacer(Modifier.width(7.dp))
                Text(post.likes.joinToString("、", transform = authorName),
                    style = MaterialTheme.typography.bodyMedium, color = colors.tertiary)
            }
            if (post.comments.isNotEmpty()) HorizontalDivider(Modifier.padding(horizontal = 9.dp))
        }
        val comments = remember(post.comments) { post.comments.associateBy { it.id } }
        for (row in if (expanded) post.comments else post.comments.take(4)) {
            val who = SpanStyle(color = colors.tertiary, fontWeight = FontWeight.Medium)
            val content = buildAnnotatedString {
                withStyle(who) { append(authorName(row.author)) }
                row.replyTo?.let { target ->
                    append(" 回复 ")
                    withStyle(who) { append(authorName(comments.getValue(target).author)) }
                }
                append("：")
                append(row.text)
            }
            Box(
                Modifier.fillMaxWidth()
                    .then(if (row.id == replyTo) Modifier.bringIntoViewRequester(commentAnchor) else Modifier)
                    .clickable(onClickLabel = "回复评论", enabled = enabled) { comment(row.id) }
                    .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 7.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(content, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (post.comments.size > 4) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "收起评论" else "查看全部 ${post.comments.size} 条评论")
            }
        }
    }
}

@Composable
private fun MomentPhotos(assets: List<MediaAsset>, model: AppViewModel, preview: (MediaAsset) -> Unit) {
    val images = model.imageAssets()
    val columns = if (assets.size == 2 || assets.size == 4) 2 else 3
    val shape = RoundedCornerShape(5.dp)
    val placeholder = MaterialTheme.colorScheme.surfaceVariant
    if (assets.size == 1) {
        val image = assets.single()
        AssetImage(
            asset = image, images = images,
            modifier = Modifier.widthIn(max = 196.dp).fillMaxWidth().height(146.dp).clip(shape)
                .background(placeholder).clickable(onClickLabel = "查看图片") { preview(image) },
            bound = 540, crop = true,
        )
        return
    }
    Column(Modifier.widthIn(max = if (columns == 2) 220.dp else 322.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (row in assets.chunked(columns)) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { image ->
                    AssetImage(
                        asset = image, images = images,
                        modifier = Modifier.weight(1f).aspectRatio(1f).clip(shape)
                            .background(placeholder).clickable(onClickLabel = "查看图片") { preview(image) },
                        bound = 420, crop = true,
                    )
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
