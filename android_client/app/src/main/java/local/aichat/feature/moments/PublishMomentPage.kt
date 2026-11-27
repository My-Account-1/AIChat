package local.aichat.feature.moments

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PeopleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import local.aichat.ui.PhotoPreview
import java.util.UUID
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.MomentDraftExit
import local.aichat.data.Friend
import local.aichat.data.MomentDraft
import local.aichat.data.MomentPhoto
import local.aichat.data.MomentPublishLimits
import local.aichat.data.fitsTextLimit
import local.aichat.data.limitText
import local.aichat.ui.Avatar
import local.aichat.ui.Header
import local.aichat.ui.SettingRow

@Composable
internal fun PublishMomentPage(
    state: AppState,
    model: AppViewModel,
    origin: ActionOrigin,
    back: () -> Unit,
    saved: () -> Unit,
) {
    val account = state.accountScope ?: return
    val entryKey = origin.entryKey
    val exitState = state.momentDraftExits[entryKey]
    if (exitState == MomentDraftExit.Closed) return
    val editor = state.momentEditor
    val previous = editor.draft
    val savedDraft = editor.savedDraft
    var sourceDraftId by rememberSaveable {
        mutableStateOf(if (editor.attempt == null) previous?.id else editor.attempt.sourceDraftId)
    }
    var id by rememberSaveable { mutableStateOf(previous?.id ?: UUID.randomUUID().toString()) }
    var submittedId by rememberSaveable { mutableStateOf(editor.attempt?.draft?.id) }
    var text by rememberSaveable { mutableStateOf(previous?.text.orEmpty()) }
    var editablePhotos by rememberSaveable(
        stateSaver = listSaver<List<MomentPhoto>, String>(
            save = { values -> values.flatMap { listOf(it.id, it.location, it.name.orEmpty()) } },
            restore = { values ->
                values.chunked(3).map { (photoId, location, name) ->
                    MomentPhoto(id = photoId, location = location, name = name.ifBlank { null })
                }
            },
        ),
    ) { mutableStateOf(previous?.photos.orEmpty()) }
    var choice by rememberSaveable { mutableStateOf(previous?.audience) }
    var showPeople by rememberSaveable { mutableStateOf(false) }
    var exit by rememberSaveable { mutableStateOf(false) }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    val finishing = exitState == MomentDraftExit.Saving
    val busy = state.isBusy(ActionTarget.MomentEditor)
    val publishing = busy && !finishing
    val limits = state.chat.momentPublishLimits
    val trimmedText = text.trim()
    val attempt = editor.attempt?.takeIf { it.draft.id == id }
    val attemptLocked = attempt != null
    val photos = attempt?.draft?.photos ?: savedDraft?.takeIf { it.id == id }?.photos ?: editablePhotos
    val friends = state.chat.friends.filter { it.state == "active" }
    val selected = choice?.intersect(friends.map(Friend::id).toSet())
    val displayedAudience = if (attempt == null) selected else attempt.draft.audience
    val latestEditor by rememberUpdatedState(editor)
    val latestSelected by rememberUpdatedState(selected)
    val latestLimits by rememberUpdatedState(limits)
    val latestBusy by rememberUpdatedState(busy)

    LaunchedEffect(exitState) {
        if (exitState == MomentDraftExit.Failed) exit = false
    }
    LaunchedEffect(attemptLocked) {
        if (attemptLocked) showPeople = false
    }
    val target = submittedId?.takeIf { it == id }
    // 同步可能在页面读到冻结尝试之前就确认发布，帖子到达也会触发一次精确查询。
    val targetVisible = target != null &&
        state.chat.moments.any { it.id == target && it.author.id == account.session.accountId }
    LaunchedEffect(account, entryKey, target, editor, targetVisible, publishing) {
        if (target != null && model.momentConfirmed(account, entryKey, target) && id == target) saved()
    }

    fun canEdit() = model.isCurrentAccount(account) && !latestBusy && latestEditor.attempt?.draft?.id != id

    fun currentPhotos(): List<MomentPhoto> =
        latestEditor.attempt?.draft?.takeIf { it.id == id }?.photos
            ?: latestEditor.savedDraft?.takeIf { it.id == id }?.photos
            ?: editablePhotos

    fun revise(photosToKeep: List<MomentPhoto> = currentPhotos()) {
        if (latestEditor.savedDraft?.id == id) sourceDraftId = id
        editablePhotos = photosToKeep
        id = UUID.randomUUID().toString()
    }

    fun addPhotos(uris: List<Uri>) {
        if (!canEdit() || uris.isEmpty()) return
        val imageLimit = latestLimits?.imageCount ?: return
        val current = currentPhotos()
        if (current.size >= imageLimit) return
        val added = uris.map { MomentPhoto(id = UUID.randomUUID().toString(), location = it.toString()) }
        val updated = (current + added).distinctBy(MomentPhoto::location).take(imageLimit)
        if (updated != current) revise(updated)
    }
    val remaining = (limits?.imageCount ?: photos.size) - photos.size
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(remaining.coerceAtLeast(2))
    ) { uris ->
        addPhotos(uris)
    }
    val singlePhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) addPhotos(listOf(uri))
    }
    fun goBack() {
        if (latestBusy) return
        if (showPeople) showPeople = false
        else if (
            latestEditor.attempt?.draft?.id == id ||
            text != latestEditor.savedDraft?.text.orEmpty() ||
            currentPhotos() != latestEditor.savedDraft?.photos.orEmpty() ||
            choice != latestEditor.savedDraft?.audience
        ) exit = true
        else back()
    }
    fun leave(keep: Boolean) {
        val candidate = MomentDraft(id = id, text = text, photos = currentPhotos(), audience = choice)
        val draft = if (keep && !candidate.isEmpty) candidate else null
        model.saveMomentDraft(account = account, entryKey = entryKey, postId = id, draft = draft)
    }
    BackHandler { goBack() }
    if (showPeople && !attemptLocked && limits != null) {
        MomentAudiencePage(
            friends = friends,
            initial = selected,
            limits = limits,
            back = { showPeople = false },
            save = {
                if (canEdit()) {
                    choice = it
                    showPeople = false
                    revise()
                }
            },
        )
        return
    }
    Header(title = "发布动态", back = ::goBack, containerColor = MaterialTheme.colorScheme.surface, backLabel = "取消") {
        val canPublish = limits?.accepts(
            text = trimmedText,
            photoCount = photos.size,
            audience = selected,
        ) == true
        Button(
            enabled = !busy && (attemptLocked || canPublish),
            modifier = Modifier.padding(end = 14.dp),
            shape = RoundedCornerShape(7.dp),
            contentPadding = PaddingValues(horizontal = 15.dp, vertical = 6.dp),
            onClick = {
                if (latestBusy || !model.isCurrentAccount(account)) return@Button
                val currentAttempt = latestEditor.attempt?.takeIf { it.draft.id == id }
                val visibleTo = latestSelected
                val draft = currentAttempt?.draft ?: MomentDraft(
                    id = id,
                    text = text.trim(),
                    photos = currentPhotos(),
                    audience = visibleTo?.toList(),
                )
                if (currentAttempt == null && latestLimits?.accepts(
                        text = draft.text,
                        photoCount = draft.photos.size,
                        audience = visibleTo,
                    ) != true
                ) return@Button
                val accepted = model.publishMoment(
                    origin = origin,
                    account = account,
                    draft = draft,
                    sourceDraftId = sourceDraftId,
                    saved = saved,
                )
                if (accepted) submittedId = draft.id
            },
        ) {
            if (publishing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text(if (attemptLocked) "原样重试" else "发布")
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).imePadding(),
        contentPadding = PaddingValues(bottom = 20.dp),
    ) {
        item {
            Column(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                val colors = MaterialTheme.colorScheme
                BasicTextField(
                    value = text,
                    onValueChange = { incoming ->
                        if (canEdit()) {
                            val limit = latestLimits?.textLength
                            // 目录到达前保存的长文可以逐步缩短，编辑时保留剩余正文。
                            val limited = if (limit != null && text.fitsTextLimit(limit)) {
                                incoming.limitText(limit)
                            } else incoming
                            val changed = limited.trim() != text.trim()
                            text = limited
                            if (changed) revise()
                        }
                    },
                    enabled = !busy && !attemptLocked,
                    minLines = 3,
                    maxLines = 9,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "动态内容" },
                    decorationBox = { field ->
                        Box(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                            if (text.isEmpty()) Text(
                                "分享这一刻",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.onSurfaceVariant,
                            )
                            field()
                        }
                    },
                )
                if (!attemptLocked) {
                    when {
                        limits == null -> Text("等待发布设置", color = colors.onSurfaceVariant)
                        !trimmedText.fitsTextLimit(limits.textLength) ->
                            Text("正文最多 ${limits.textLength} 字", color = colors.error)
                        remaining < 0 -> Text("最多添加 ${limits.imageCount} 张图片", color = colors.error)
                    }
                }
                Spacer(Modifier.height(12.dp))
                val cells = if (remaining > 0) photos + listOf(null) else photos
                for (row in cells.chunked(3)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { value ->
                            Box(
                                Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(7.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .then(
                                        if (value == null) Modifier.clickable(enabled = !busy && !attemptLocked) {
                                            val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            if (remaining == 1) singlePhoto.launch(request) else picker.launch(request)
                                        } else Modifier.clickable(onClickLabel = "查看图片") {
                                            preview = value.id
                                        }
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (value == null) {
                                    Icon(Icons.Outlined.AddPhotoAlternate, "添加图片")
                                } else {
                                    PhotoThumbnail(value.location)
                                    IconButton(
                                        onClick = { if (canEdit()) revise(currentPhotos().filterNot { it.id == value.id }) },
                                        enabled = !busy && !attemptLocked,
                                        modifier = Modifier.align(Alignment.TopEnd),
                                    ) {
                                        Surface(shape = MaterialTheme.shapes.small, color = colors.surface) {
                                            Icon(Icons.Outlined.Close, "移除图片", Modifier.padding(2.dp))
                                        }
                                    }
                                }
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 18.dp)) {
                HorizontalDivider()
                SettingRow(
                    title = "谁可以看",
                    icon = if (displayedAudience == null) Icons.Outlined.PeopleOutline else Icons.Outlined.Lock,
                    value = when {
                        displayedAudience == null -> "全部 AI 好友"
                        limits == null -> "指定好友"
                        !limits.acceptsAudience(displayedAudience) -> "重新选择好友"
                        else -> "指定 ${displayedAudience.size} 位 AI 好友"
                    },
                    click = if (busy || attemptLocked || limits == null) null else ({ showPeople = true }),
                )
                HorizontalDivider()
            }
        }
    }
    val previewIndex = photos.indexOfFirst { it.id == preview }
    if (previewIndex >= 0) {
        PhotoPreview(
            count = photos.size,
            initial = previewIndex,
            dismiss = { preview = null },
        ) { index, modifier ->
            coil3.compose.AsyncImage(
                model = photos[index].location.toUri(),
                contentDescription = "草稿图片",
                modifier = modifier,
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            )
        }
    }
    if (exit) {
        AlertDialog(
            onDismissRequest = { if (!finishing) exit = false },
            title = { Text("保留当前内容？") },
            confirmButton = { Button(onClick = { leave(true) }, enabled = !finishing) { Text("保留") } },
            dismissButton = { TextButton(onClick = { leave(false) }, enabled = !finishing) { Text("不保留") } },
        )
    }
}

@Composable
private fun PhotoThumbnail(location: String) {
    AsyncImage(
        model = location.toUri(),
        contentDescription = "待发布图片",
        modifier = Modifier.fillMaxSize(),
        contentScale = ContentScale.Crop,
    )
}

@Composable
private fun MomentAudiencePage(
    friends: List<Friend>,
    initial: Set<String>?,
    limits: MomentPublishLimits,
    back: () -> Unit,
    save: (List<String>?) -> Unit,
) {
    var anyone by rememberSaveable { mutableStateOf(initial == null) }
    var ids by rememberSaveable { mutableStateOf(initial.orEmpty().toList()) }
    val allowed = friends.map(Friend::id).toSet()
    val selected = ids.filter { it in allowed }
    Header(title = "谁可以看", back = back) {
        TextButton(
            onClick = {
                val choice = if (anyone) null else ids.filter { it in allowed }
                if (limits.acceptsAudience(choice)) save(choice)
            },
            enabled = anyone || limits.acceptsAudience(selected),
        ) { Text("完成") }
    }
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        item {
            Column(Modifier.selectableGroup()) {
                AudienceOption("全部 AI 好友", selected = anyone) { anyone = true }
                HorizontalDivider()
                AudienceOption("指定好友（最多 ${limits.audienceCount} 位）", selected = !anyone) { anyone = false }
                HorizontalDivider()
            }
        }
        if (!anyone) {
            if (friends.isEmpty()) {
                item {
                    Text("暂无好友", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(friends, key = Friend::id) { friend ->
                val checked = friend.id in selected
                MomentPersonRow(
                    friend = friend,
                    selected = checked,
                    enabled = checked || selected.size < limits.audienceCount,
                ) { chosen ->
                    val updated = if (chosen) (ids + friend.id).distinct() else ids - friend.id
                    if (!chosen || limits.acceptsAudience(updated.filter { it in allowed })) ids = updated
                }
            }
        }
    }
}

@Composable
private fun AudienceOption(title: String, selected: Boolean, select: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = select)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        RadioButton(selected = selected, onClick = null)
    }
}

@Composable
private fun MomentPersonRow(
    friend: Friend,
    selected: Boolean,
    enabled: Boolean,
    toggle: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = toggle)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(size = 32, imageData = friend.avatar, description = null)
        Text(friend.displayName, Modifier.weight(1f).padding(horizontal = 12.dp))
        Checkbox(checked = selected, enabled = enabled, onCheckedChange = null)
    }
}
