package local.aichat.feature.moments

import android.content.ContentResolver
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import local.aichat.ui.PhotoPreview
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.MomentDraftExit
import local.aichat.data.DEFAULT_MOMENT_PHOTO_NAME
import local.aichat.data.Friend
import local.aichat.data.MOMENT_AUDIENCE_LIMIT
import local.aichat.data.MomentDraft
import local.aichat.data.MomentPhoto
import local.aichat.data.isValidMomentAudience
import local.aichat.data.limitText
import local.aichat.data.resolveMediaUploadName
import local.aichat.platform.mediaInput
import local.aichat.ui.Avatar
import local.aichat.ui.Header
import local.aichat.ui.SettingRow

private const val PHOTOS_WITH_NAME_MARKER = "moment_photos_with_name"

private fun MomentPhoto.needsDisplayName(): Boolean =
    name.isNullOrBlank() && location.toUri().scheme != ContentResolver.SCHEME_FILE

@Composable
internal fun PublishMomentPage(
    state: AppState,
    model: AppViewModel,
    entryKey: String,
    back: () -> Unit,
    saved: () -> Unit,
) {
    val account = state.accountScope ?: return
    val exitState = state.momentDraftExits[entryKey]
    if (exitState == MomentDraftExit.Closed) return
    val previous = state.momentDraft
    val savedDraft = state.savedMomentDraft
    val restoredAttempt = previous?.id?.let { draftId ->
        state.attemptedMoments[draftId]?.takeIf { it.sessionId == account.session.id }
    }
    val sourceDraftId by rememberSaveable {
        mutableStateOf(
            if (restoredAttempt != null) restoredAttempt.sourceDraftId else previous?.id
        )
    }
    var id by rememberSaveable { mutableStateOf(previous?.id ?: UUID.randomUUID().toString()) }
    if (id == state.confirmedMomentId || id in state.settledMomentIds) {
        LaunchedEffect(id) { saved() }
        return
    }
    var text by rememberSaveable { mutableStateOf(previous?.text.orEmpty()) }
    var photos by rememberSaveable(
        stateSaver = listSaver<List<MomentPhoto>, String>(
            save = { selected ->
                listOf(PHOTOS_WITH_NAME_MARKER) + selected.flatMap { listOf(it.id, it.location, it.name.orEmpty()) }
            },
            restore = { savedPhotos ->
                if (savedPhotos.firstOrNull() == PHOTOS_WITH_NAME_MARKER) {
                    savedPhotos.drop(1).chunked(3).map { (photoId, location, name) ->
                        MomentPhoto(
                            id = photoId,
                            location = location,
                            name = name.ifBlank { null },
                        )
                    }
                } else {
                    savedPhotos.chunked(2).map { (photoId, location) ->
                        MomentPhoto(id = photoId, location = location)
                    }
                }
            },
        ),
    ) { mutableStateOf(previous?.photos.orEmpty()) }
    var choice by rememberSaveable { mutableStateOf(previous?.audience) }
    var showPeople by rememberSaveable { mutableStateOf(false) }
    var exit by rememberSaveable { mutableStateOf(false) }
    val finishing = exitState == MomentDraftExit.Saving
    val busy = state.busy || finishing
    val latestAccount by rememberUpdatedState(account)
    LaunchedEffect(exitState) {
        if (exitState == MomentDraftExit.Failed) exit = false
    }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    val activeAttempt = state.attemptedMoments[id]?.takeIf { it.sessionId == account.session.id }
    val hasPersistedMedia = activeAttempt != null && activeAttempt.imageIds.size == activeAttempt.photoIds.size
    val resolver = LocalContext.current.contentResolver
    val pendingPhotoNames = photos.filter(MomentPhoto::needsDisplayName)
    val nextPendingPhoto = pendingPhotoNames.firstOrNull()
    val namesReady = pendingPhotoNames.isEmpty()
    LaunchedEffect(account, hasPersistedMedia, nextPendingPhoto?.id, nextPendingPhoto?.location) {
        if (hasPersistedMedia) return@LaunchedEffect
        val pending = nextPendingPhoto ?: return@LaunchedEffect
        val resolved = withContext(Dispatchers.IO) {
            resolveMediaUploadName(
                resolver = resolver,
                uri = pending.location.toUri(),
                fallback = DEFAULT_MOMENT_PHOTO_NAME,
            )
        }
        ensureActive()
        if (latestAccount !== account) return@LaunchedEffect
        val current = photos
        val updated = current.map { item ->
            if (item.id == pending.id && item.location == pending.location && item.name.isNullOrBlank()) {
                item.copy(name = resolved)
            } else {
                item
            }
        }
        if (updated != current) photos = updated
    }
    val friends = state.chat.friends.filter { it.state == "active" }
    val selected = choice?.intersect(friends.map(Friend::id).toSet())
    val syncedOwnMatch = state.canSettleMoment(account, id, sourceDraftId)
    LaunchedEffect(account, id, syncedOwnMatch, sourceDraftId, state.chat.snapshotEpoch) {
        if (syncedOwnMatch) {
            model.settlePublishedMoment(account, id, sourceDraftId)
        }
    }
    val attemptLocked = activeAttempt != null || syncedOwnMatch
    val audienceNarrowed = activeAttempt != null && (
        activeAttempt.publicAudience != (selected == null) ||
            (!activeAttempt.publicAudience && selected != activeAttempt.audience.toSet())
        )
    LaunchedEffect(attemptLocked) {
        if (attemptLocked && showPeople) showPeople = false
    }
    val latestBusy by rememberUpdatedState(busy)
    fun hasSyncedOwnMatch() = model.state.value.canSettleMoment(account, id, sourceDraftId)
    val latestSelected by rememberUpdatedState(selected)
    val tupleAvailable = activeAttempt == null || (activeAttempt.text == text.trim() && activeAttempt.photoIds == photos.map { it.id })
    fun canEdit() = model.isCurrentAccount(account) && !latestBusy &&
        model.currentMomentAttempt(account, id) == null && !hasSyncedOwnMatch()
    fun changePhotos(values: List<MomentPhoto>) {
        if (!canEdit()) return
        photos = values
        id = UUID.randomUUID().toString()
    }
    fun addPhotos(uris: List<Uri>) {
        if (busy || attemptLocked || uris.isEmpty()) return
        val added = uris.map { MomentPhoto(id = UUID.randomUUID().toString(), location = it.toString()) }
        val updated = (photos + added).distinctBy(MomentPhoto::location).take(9)
        if (updated != photos) changePhotos(updated)
    }
    val remaining = 9 - photos.size
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(remaining.coerceAtLeast(2))
    ) { uris ->
        addPhotos(uris)
    }
    val singlePhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) addPhotos(listOf(uri))
    }
    fun goBack() {
        if (busy) return
        if (showPeople) showPeople = false
        else if (
            (activeAttempt != null && id != savedDraft?.id) ||
            text != savedDraft?.text.orEmpty() ||
            photos != savedDraft?.photos.orEmpty() ||
            choice != savedDraft?.audience
        ) exit = true
        else back()
    }
    fun leave(keep: Boolean) {
        val candidate = MomentDraft(id = id, text = text, photos = photos, audience = choice)
        val draft = if (keep && !candidate.isEmpty) candidate else null
        model.saveMomentDraft(account, entryKey, draft)
    }
    BackHandler { goBack() }
    if (showPeople && !attemptLocked) {
        MomentAudiencePage(
            friends = friends,
            initial = selected,
            back = { showPeople = false },
            save = {
                if (canEdit()) {
                    choice = it
                    showPeople = false
                    id = UUID.randomUUID().toString()
                }
            },
        )
        return
    }
    Header(title = "发布动态", back = ::goBack, containerColor = MaterialTheme.colorScheme.surface, backLabel = "取消") {
        Button(
            enabled = !busy && (syncedOwnMatch || (tupleAvailable && (namesReady || hasPersistedMedia) &&
                (activeAttempt != null || selected.isValidMomentAudience()) &&
                (text.isNotBlank() || photos.isNotEmpty()))),
            modifier = Modifier.padding(end = 14.dp),
            shape = RoundedCornerShape(7.dp),
            contentPadding = PaddingValues(horizontal = 15.dp, vertical = 6.dp),
            onClick = {
                if (latestBusy || latestAccount !== account || !model.isCurrentAccount(account)) return@Button
                if (hasSyncedOwnMatch()) {
                    model.settlePublishedMoment(account, id, sourceDraftId)
                    return@Button
                }
                val currentAttempt = model.currentMomentAttempt(account, id)
                val hasPersistedAttemptMedia =
                    currentAttempt != null && currentAttempt.imageIds.size == currentAttempt.photoIds.size
                val currentSelected = if (currentAttempt == null) latestSelected
                    else currentAttempt.audience.toSet().takeUnless { currentAttempt.publicAudience }
                if (
                    (!hasPersistedAttemptMedia && photos.any(MomentPhoto::needsDisplayName)) ||
                    (currentAttempt == null && !currentSelected.isValidMomentAudience()) ||
                    (text.isBlank() && photos.isEmpty()) ||
                    (currentAttempt != null &&
                        (currentAttempt.text != text.trim() || currentAttempt.photoIds != photos.map { it.id }))
                ) return@Button
                model.publishMoment(
                    account = account,
                    id = id,
                    sourceDraftId = sourceDraftId,
                    text = text.trim(),
                    audience = currentSelected,
                    images = photos.map { value ->
                        value.id to {
                            mediaInput(
                                resolver = resolver,
                                uri = value.location.toUri(),
                                fallback = DEFAULT_MOMENT_PHOTO_NAME,
                                fixedName = value.name,
                            )
                        }
                    },
                    saved = saved,
                    photoLocations = photos.map(MomentPhoto::location),
                )
            },
        ) {
            if (state.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text(when {
                syncedOwnMatch -> "完成确认"
                activeAttempt != null -> "原样重试"
                else -> "发布"
            })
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
                            val limited = incoming.limitText(state.chat.momentTextLimit)
                            val changed = limited.trim() != text.trim()
                            text = limited
                            if (changed) id = UUID.randomUUID().toString()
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
                Spacer(Modifier.height(12.dp))
                val cells = if (photos.size < 9) photos + listOf(null) else photos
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
                                            if (value.location.isNotBlank()) preview = value.location
                                        }
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (value == null) {
                                    Icon(Icons.Outlined.AddPhotoAlternate, "添加图片")
                                } else {
                                    PhotoThumbnail(value.location)
                                    IconButton(
                                        onClick = { changePhotos(photos - value) },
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
                    icon = if (selected == null) Icons.Outlined.PeopleOutline else Icons.Outlined.Lock,
                    value = when {
                        selected == null -> "全部 AI 好友"
                        selected.isEmpty() -> "重新选择好友"
                        else -> "指定 ${selected.size} 位 AI 好友"
                    },
                    click = if (busy || attemptLocked) null else ({ showPeople = true }),
                )
                if (audienceNarrowed) {
                    Text(
                        "部分好友状态已变化。若上次未发布，原样重试会按原可见范围发布；也可等待同步",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )
                }
                HorizontalDivider()
            }
        }
    }
    preview?.let { location ->
        PhotoPreview(
            count = photos.size,
            initial = photos.indexOfFirst { it.location == location },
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
                if (choice.isValidMomentAudience()) save(choice)
            },
            enabled = anyone || selected.isValidMomentAudience(),
        ) { Text("完成") }
    }
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        item {
            Column(Modifier.selectableGroup()) {
                AudienceOption("全部 AI 好友", selected = anyone) { anyone = true }
                HorizontalDivider()
                AudienceOption("指定好友（最多 $MOMENT_AUDIENCE_LIMIT 位）", selected = !anyone) { anyone = false }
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
                    enabled = checked || selected.size < MOMENT_AUDIENCE_LIMIT,
                ) { chosen ->
                    val updated = if (chosen) (ids + friend.id).distinct() else ids - friend.id
                    if (!chosen || updated.count { it in allowed } <= MOMENT_AUDIENCE_LIMIT) ids = updated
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
