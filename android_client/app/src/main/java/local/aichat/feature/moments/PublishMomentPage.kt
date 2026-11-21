package local.aichat.feature.moments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.Friend
import local.aichat.data.MomentDraft
import local.aichat.data.MomentPhoto
import local.aichat.platform.mediaInput
import local.aichat.ui.Avatar
import local.aichat.ui.Header
import local.aichat.ui.SettingRow

@Composable
internal fun PublishMomentPage(
    state: AppState,
    model: AppViewModel,
    back: () -> Unit,
    saved: () -> Unit,
) {
    val previous = state.momentDraft
    var id by rememberSaveable { mutableStateOf(previous?.id ?: UUID.randomUUID().toString()) }
    var text by rememberSaveable { mutableStateOf(previous?.text.orEmpty()) }
    var photos by rememberSaveable(
        stateSaver = listSaver<List<MomentPhoto>, String>(
            save = { selected -> selected.flatMap { listOf(it.id, it.location) } },
            restore = { savedPhotos -> savedPhotos.chunked(2).map { (id, location) -> MomentPhoto(id, location) } },
        ),
    ) { mutableStateOf(previous?.photos.orEmpty()) }
    var choice by rememberSaveable { mutableStateOf(previous?.audience) }
    var showPeople by rememberSaveable { mutableStateOf(false) }
    var exit by rememberSaveable { mutableStateOf(false) }
    var finishing by remember { mutableStateOf(false) }
    val resolver = LocalContext.current.contentResolver
    val friends = state.chat.friends.filter { it.state == "active" }
    val selected = choice?.intersect(friends.map(Friend::id).toSet())
    fun changePhotos(values: List<MomentPhoto>) {
        photos = values
        id = UUID.randomUUID().toString()
    }
    fun addPhotos(uris: List<Uri>) {
        val added = uris.map { MomentPhoto(id = UUID.randomUUID().toString(), location = it.toString()) }
        if (added.isNotEmpty()) changePhotos((photos + added).distinctBy(MomentPhoto::location).take(9))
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
        if (state.busy || finishing) return
        if (showPeople) showPeople = false
        else if (text.isNotBlank() || photos.isNotEmpty() || choice != null || previous != null) exit = true
        else back()
    }
    fun leave(keep: Boolean) {
        val draft = if (keep && (text.isNotBlank() || photos.isNotEmpty() || choice != null))
            MomentDraft(id = id, text = text, photos = photos, audience = choice)
        else null
        finishing = true
        model.saveMomentDraft(draft) { success ->
            finishing = false
            if (success) back() else exit = false
        }
    }
    BackHandler { goBack() }
    if (showPeople) {
        MomentAudiencePage(
            friends = friends,
            initial = selected,
            back = { showPeople = false },
            save = {
                choice = it
                showPeople = false
                id = UUID.randomUUID().toString()
            },
        )
        return
    }
    Header(title = "发布动态", back = ::goBack, containerColor = MaterialTheme.colorScheme.surface, backLabel = "取消") {
        Button(
            enabled = !state.busy && (selected == null || selected.isNotEmpty()) &&
                (text.isNotBlank() || photos.isNotEmpty()),
            modifier = Modifier.padding(end = 14.dp),
            shape = RoundedCornerShape(7.dp),
            contentPadding = PaddingValues(horizontal = 15.dp, vertical = 6.dp),
            onClick = {
                model.publishMoment(
                    id = id, text = text.trim(), audience = selected,
                    images = photos.map { value ->
                        value.id to { mediaInput(resolver, value.location.toUri(), "图片.png") }
                    },
                    saved = saved,
                )
            },
        ) {
            if (state.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text("发布")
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
                    onValueChange = { text = it.take(4000); id = UUID.randomUUID().toString() },
                    enabled = !state.busy,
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
                                        if (value == null) Modifier.clickable(enabled = !state.busy) {
                                            val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            if (remaining == 1) singlePhoto.launch(request) else picker.launch(request)
                                        } else Modifier
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (value == null) {
                                    Icon(Icons.Outlined.AddPhotoAlternate, "添加图片")
                                } else {
                                    PhotoThumbnail(value.location)
                                    IconButton(
                                        onClick = { changePhotos(photos - value) },
                                        enabled = !state.busy,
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
                    value = if (selected == null) "全部 AI 好友" else "指定 ${selected.size} 位 AI 好友",
                    click = if (state.busy) null else ({ showPeople = true }),
                )
                HorizontalDivider()
            }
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
    val resolver = LocalContext.current.contentResolver
    val bitmap by produceState<Bitmap?>(null, location) {
        value = withContext(Dispatchers.IO) {
            try {
                val uri = location.toUri()
                if (Build.VERSION.SDK_INT >= 29 && uri.scheme == "content") {
                    resolver.loadThumbnail(uri, Size(420, 420), null)
                } else {
                    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, info) }
                    val ratio = maxOf(info.outWidth, info.outHeight) / 420
                    val options = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit(ratio).coerceAtLeast(1) }
                    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                }
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    }
    bitmap?.let { Image(it.asImageBitmap(), "待发布图片", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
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
    Header(title = "谁可以看", back = back) {
        TextButton(
            onClick = { save(if (anyone) null else ids.filter { it in allowed }) },
            enabled = anyone || ids.any { it in allowed },
        ) { Text("完成") }
    }
    LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        item {
            Column(Modifier.selectableGroup()) {
                AudienceOption("全部 AI 好友", selected = anyone) { anyone = true }
                HorizontalDivider()
                AudienceOption("指定好友", selected = !anyone) { anyone = false }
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
                MomentPersonRow(friend, friend.id in ids) { checked ->
                    ids = if (checked) ids + friend.id else ids - friend.id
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
private fun MomentPersonRow(friend: Friend, selected: Boolean, toggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = toggle)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(size = 32, imageData = friend.avatar, description = null)
        Text(friend.displayName, Modifier.weight(1f).padding(horizontal = 12.dp))
        Checkbox(checked = selected, onCheckedChange = null)
    }
}
