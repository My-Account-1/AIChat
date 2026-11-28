package local.aichat.feature.moments

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.imageAssets
import local.aichat.app.momentCommentTargetKey
import local.aichat.data.Friend
import local.aichat.data.MediaAsset
import local.aichat.data.MomentPerson
import local.aichat.data.MomentFeed
import local.aichat.data.MomentDiscussion
import local.aichat.data.MomentLikers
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
    val browse = model.momentBrowse
    val snapshot = state.chat.snapshotEpoch
    val (feedResult, retryFeed) = observeMomentContent(account to snapshot) {
        browse.observeFeed(account.session, snapshot)
    }
    val feed = feedResult?.getOrNull() ?: MomentFeed()
    val loading = rememberMomentFeedLoading(
        account = account,
        snapshot = snapshot,
        feed = feed,
        connected = state.connected && feedResult?.isSuccess == true,
        browse = browse,
    )
    val feedScroll = rememberLazyListState()
    var discussionPost by rememberSaveable { mutableStateOf<String?>(null) }
    var likersOpen by rememberSaveable { mutableStateOf(false) }
    val selectedDiscussion = discussionPost?.let { id -> feed.posts.firstOrNull { it.id == id } }
    val discussionId = selectedDiscussion?.id
    val discussionKey = Triple(account, snapshot, discussionId)
    val comments = if (discussionId != null && !likersOpen) observeMomentContent(discussionKey) {
        browse.observeComments(account.session, snapshot, discussionId)
    } else null
    val likers = if (discussionId != null && likersOpen) observeMomentContent(discussionKey) {
        browse.observeLikers(account.session, snapshot, discussionId)
    } else null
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
    val knownComments = comments?.first?.getOrNull()
    val checkingCommentPost = !feed.loaded || commentPost in feed.refresh ||
        post != null && replyTo != null && (knownComments == null || !knownComments.loaded || knownComments.nextAfter != null)
    val parent = knownComments?.comments?.firstOrNull { it.id == replyTo }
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
    fun openComment(postId: String, reply: String?) {
        val clickedKey = momentCommentTargetKey(postId, reply)
        if (clickedKey in pendingDraftRemovals && clickedKey != activeTargetKey) {
            commentDrafts.removeState(clickedKey)
            pendingDraftRemovals = ArrayList(pendingDraftRemovals - clickedKey)
        }
        keepOpenAfterCleanup = clickedKey.takeIf {
            !state.isBusy(ActionTarget.Moment(postId)) && it != activeTargetKey
        }
        actionPost = null
        replyTo = reply
        commentPost = postId
    }

    fun openDiscussion(postId: String, likes: Boolean) {
        actionPost = null
        closeComment()
        discussionPost = postId
        likersOpen = likes
    }

    val discussionHidden = discussionPost != null && discussionId == null && feed.loaded && discussionPost !in feed.refresh
    LaunchedEffect(discussionHidden) {
        if (discussionHidden) {
            discussionPost = null
            closeComment()
            model.showError("这条动态已不可见")
        }
    }

    fun goBack() {
        when {
            visibleActionPost != null -> actionPost = null
            commentPost != null -> closeComment()
            discussionPost != null -> discussionPost = null
            else -> back()
        }
    }
    BackHandler(enabled = commentPost != null || visibleActionPost != null || discussionPost != null) { goBack() }
    val title = when {
        discussionPost == null -> "朋友圈"
        likersOpen -> "点赞"
        else -> "评论"
    }
    Header(title = title, back = ::goBack) {
        if (discussionPost == null) {
            IconButton(onClick = publish, enabled = !state.isBusy(ActionTarget.MomentEditor)) {
                Icon(Icons.Outlined.CameraAlt, contentDescription = "发布动态")
            }
        }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        val body = Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surface)
        if (feedResult?.isFailure == true) {
            Box(body) { MomentReadError(retryFeed) }
        } else if (discussionPost != null) {
            when {
                discussionId == null -> Box(body) {
                    when {
                        !state.connected -> Text("连接后加载", Modifier.padding(16.dp))
                        loading.hasFailedRefresh(feed) && loading.failedRefresh[discussionPost] == feed.refresh[discussionPost] ->
                            TextButton(onClick = { loading.refreshRetry++ }) { Text("重试更新动态") }
                        else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                likers != null -> key(discussionId) {
                    val page = likers.first?.getOrNull() ?: MomentLikers()
                    LazyColumn(body) {
                        if (likers.first?.isFailure == true) {
                            item { MomentReadError(likers.second) }
                        } else {
                            items(page.people, key = MomentPerson::id) { person ->
                                Text(
                                    personName(person),
                                    Modifier.fillMaxWidth().clickable { openAuthor(person.id) }
                                        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                                )
                                HorizontalDivider()
                            }
                            item {
                                MomentPageFooter(
                                    loaded = page.loaded,
                                    after = page.nextAfter,
                                    connected = state.connected,
                                    moreLabel = "更多点赞",
                                    emptyLabel = "暂无点赞".takeIf { page.people.isEmpty() },
                                ) { after -> browse.loadLikers(account.session, snapshot, discussionId, after) }
                            }
                        }
                    }
                }
                comments != null -> key(discussionId) {
                    val page = knownComments ?: MomentDiscussion()
                    val enabled = !state.isBusy(ActionTarget.Moment(discussionId))
                    LazyColumn(body) {
                        if (comments.first?.isFailure == true) {
                            item { MomentReadError(comments.second) }
                        } else {
                            items(page.comments, key = { it.id }) { row ->
                                MomentCommentRow(
                                    comment = row,
                                    personName = ::personName,
                                    enabled = enabled,
                                    reply = { openComment(discussionId, row.id) },
                                )
                            }
                            item {
                                MomentPageFooter(
                                    loaded = page.loaded,
                                    after = page.nextAfter,
                                    connected = state.connected,
                                    moreLabel = "更多评论",
                                    emptyLabel = "暂无评论".takeIf { page.comments.isEmpty() },
                                ) { after -> browse.loadComments(account.session, snapshot, discussionId, after) }
                            }
                        }
                    }
                    TextButton(
                        onClick = { openComment(discussionId, null) },
                        enabled = enabled,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) { Text("写评论") }
                }
            }
        } else LazyColumn(modifier = body, state = feedScroll) {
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
                    comment = { openComment(item.id, null) },
                    openComments = { openDiscussion(item.id, likes = false) },
                    openLikers = { openDiscussion(item.id, likes = true) },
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
                    limit = state.chat.momentPublishLimits?.textLength ?: Int.MAX_VALUE,
                    postId = post.id,
                    replyTo = parent?.id,
                    snapshot = snapshot,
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
    actionsOpen: Boolean,
    toggleActions: () -> Unit,
    openAuthor: () -> Unit,
    preview: (MediaAsset) -> Unit,
    like: () -> Unit,
    comment: () -> Unit,
    openComments: () -> Unit,
    openLikers: () -> Unit,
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
                    comment = comment,
                )
            }
            if (post.likeCount > 0 || post.hasComments) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(colors.surfaceContainer),
                ) {
                    if (post.likeCount > 0) {
                        Text(
                            text = "${post.likeCount} 人点赞 · ${post.likes.joinToString("、", transform = authorName)}",
                            modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "查看点赞", onClick = openLikers)
                                .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.tertiary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (post.hasComments) {
                        TextButton(onClick = openComments) { Text("查看评论") }
                    }
                }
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
