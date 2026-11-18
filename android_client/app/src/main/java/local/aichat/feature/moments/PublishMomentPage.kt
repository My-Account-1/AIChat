package local.aichat.feature.moments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.data.Friend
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
    var id by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var text by rememberSaveable { mutableStateOf("") }
    var photos by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var choice by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var showPeople by rememberSaveable { mutableStateOf(false) }
    val resolver = LocalContext.current.contentResolver
    val friends = state.chat.friends.filter { it.state == "active" }
    val selected = choice?.intersect(friends.map(Friend::id).toSet())
    fun changePhotos(values: List<String>) {
        photos = values.toList()
        id = UUID.randomUUID().toString()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(9)) { uris ->
        if (uris.isNotEmpty()) changePhotos((photos + uris.map(Uri::toString)).distinct().take(9))
    }
    Header(title = "发布动态", back = back) {
        TextButton(
            enabled = !state.busy && (selected == null || selected.isNotEmpty()) &&
                (text.isNotBlank() || photos.isNotEmpty()),
            onClick = {
                model.publishMoment(
                    id = id, text = text.trim(), audience = selected,
                    images = photos.map { value ->
                        value to { mediaInput(resolver, value.toUri(), "图片.png") }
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
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(bottom = 20.dp),
    ) {
        item {
            Column(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(4000); id = UUID.randomUUID().toString() },
                    label = { Text("动态内容") },
                    enabled = !state.busy,
                    minLines = 3,
                    maxLines = 9,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                val cells = photos.map<String, String?> { it } + if (photos.size < 9) listOf(null) else emptyList()
                for (row in cells.chunked(3)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { value ->
                            Box(
                                Modifier.weight(1f).aspectRatio(1f)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .then(
                                        if (value == null) Modifier.clickable(enabled = !state.busy) {
                                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                        } else Modifier
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (value == null) {
                                    Icon(Icons.Outlined.AddPhotoAlternate, "添加图片")
                                } else {
                                    PhotoThumbnail(value)
                                    IconButton(
                                        onClick = { changePhotos(photos - value) },
                                        enabled = !state.busy,
                                        modifier = Modifier.align(Alignment.TopEnd),
                                    ) {
                                        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface) {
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
            Spacer(Modifier.height(10.dp))
            SettingRow(
                title = "谁可以看",
                value = if (selected == null) "全部好友" else "指定 ${selected.size} 位",
                click = if (state.busy) null else ({ showPeople = true }),
            )
        }
    }
    if (showPeople) {
        MomentPeopleDialog(
            title = "谁可以看",
            friends = friends,
            initial = selected.orEmpty(),
            dismiss = { showPeople = false },
            all = {
                choice = null
                showPeople = false
                id = UUID.randomUUID().toString()
            },
            confirm = {
                choice = it
                showPeople = false
                id = UUID.randomUUID().toString()
            },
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
                if (Build.VERSION.SDK_INT >= 29) {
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
internal fun MomentPeopleDialog(
    title: String,
    friends: List<Friend>,
    initial: Collection<String>,
    dismiss: () -> Unit,
    all: (() -> Unit)? = null,
    confirm: (List<String>) -> Unit,
) {
    var ids by rememberSaveable { mutableStateOf(initial.toList()) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column {
                if (all != null) TextButton(onClick = all) { Text("全部好友") }
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(friends, key = Friend::id) { friend ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(
                                value = friend.id in ids,
                                role = Role.Checkbox,
                                onValueChange = { checked ->
                                    ids = if (checked) ids + friend.id else ids - friend.id
                                },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(size = 32, imageData = friend.avatar, description = null)
                            Text(friend.displayName, Modifier.weight(1f).padding(horizontal = 12.dp))
                            Checkbox(checked = friend.id in ids, onCheckedChange = null)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { confirm(ids) }, enabled = all == null || ids.isNotEmpty()) {
                Text(if (all == null) "完成" else "指定好友")
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
