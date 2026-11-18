package local.aichat.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import local.aichat.app.AppViewModel
import local.aichat.data.MediaAsset
import local.aichat.data.MediaInput
import local.aichat.platform.mediaInput
import local.aichat.platform.recordVoice

private data class AttachmentAction(
    val title: String,
    val icon: ImageVector,
    val select: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatMediaMenus(
    menu: String?,
    setMenu: (String?) -> Unit,
    model: AppViewModel,
    personal: List<MediaAsset>,
    busy: Boolean,
    upload: (String, () -> MediaInput) -> Unit,
    sendSticker: (MediaAsset) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val images =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) upload("image") { mediaInput(resolver, uri, "图片.png") }
        }
    val files =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) upload("file") { mediaInput(resolver, uri, "文件.txt") }
        }
    val import =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                model.uploadMedia("sticker", { mediaInput(resolver, uri, "表情.png") }) {}
        }
    if (menu == null) return
    ModalBottomSheet(
        onDismissRequest = { setMenu(null) },
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        if (menu == "tools") {
            val actions =
                listOf(
                    AttachmentAction("图片", Icons.Outlined.Image) {
                        setMenu(null)
                        images.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly
                            )
                        )
                    },
                    AttachmentAction("文件", Icons.AutoMirrored.Outlined.InsertDriveFile) {
                        setMenu(null)
                        files.launch(arrayOf("*/*"))
                    },
                    AttachmentAction("表情", Icons.Outlined.EmojiEmotions) { setMenu("stickers") },
                )
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                actions.forEach { item ->
                    Column(
                        Modifier.weight(1f)
                            .clickable(enabled = !busy, onClick = item.select)
                            .padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(item.icon, contentDescription = null, modifier = Modifier.size(28.dp))
                        Text(item.title, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        } else {
            StickerPicker(
                model = model,
                personal = personal,
                busy = busy,
                add = { import.launch(arrayOf("image/*")) },
                send = { asset ->
                    sendSticker(asset)
                    setMenu(null)
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StickerPicker(
    model: AppViewModel,
    personal: List<MediaAsset>,
    busy: Boolean,
    add: () -> Unit,
    send: (MediaAsset) -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var catalog by remember { mutableStateOf(emptyList<MediaAsset>()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh) {
        loading = true
        failed = false
        try {
            catalog = model.stickerCatalog()
        } catch (_: IOException) {
            failed = true
        } finally {
            loading = false
        }
    }
    PrimaryTabRow(selectedTabIndex = tab) {
        Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("我的表情") })
        Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("公共表情") })
    }
    val items =
        if (tab == 0) (personal + catalog.filterNot { it.public }).distinctBy { it.id }
        else catalog.filter { it.public }
    if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (tab == 1 && items.isEmpty() && !loading) {
        Column(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(if (failed) "表情加载失败" else "暂无公共表情", style = MaterialTheme.typography.bodyMedium)
            if (failed) TextButton(onClick = { refresh++ }) { Text("重试") }
        }
    } else {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(68.dp),
            modifier = Modifier.fillMaxWidth().heightIn(max = 276.dp),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (tab == 0)
                item {
                    Column(
                        Modifier.height(66.dp).clickable(enabled = !busy, onClick = add),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null)
                        Text("添加", style = MaterialTheme.typography.labelMedium)
                    }
                }
            items(items, key = { it.id }) { asset ->
                ChatAssetImage(
                    asset,
                    model,
                    Modifier.height(66.dp).clickable(enabled = !busy) { send(asset) },
                    bound = 192,
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
}

private data class Recording(val file: File, val duration: Long)

@Composable
internal fun ChatVoiceInput(
    model: AppViewModel,
    busy: Boolean,
    playback: VoicePlayback,
    maxSeconds: Int,
    onSend: (File, () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var job by remember { mutableStateOf<Job?>(null) }
    var stop by remember { mutableStateOf<CompletableDeferred<Unit>?>(null) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var inFlight by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    fun start() {
        val signal = CompletableDeferred<Unit>()
        stop = signal
        seconds = 0
        job = scope.launch {
            var file: File? = null
            try {
                file = File.createTempFile("recording-", ".wav", context.cacheDir)
                val duration = recordVoice(file, signal, maxSeconds)
                if (duration >= 250) recording = Recording(file, duration)
                else model.showError("录音太短")
            } catch (_: SecurityException) {
                model.showError("录音需要麦克风权限")
            } catch (_: IOException) {
                model.showError("无法录音")
            } catch (_: IllegalStateException) {
                model.showError("麦克风暂不可用")
            } finally {
                if (recording?.file != file) file?.delete()
                stop = null
            }
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) start() else model.showError("录音需要麦克风权限")
        }
    LaunchedEffect(stop) {
        if (stop != null)
            while (true) {
                delay(1000)
                seconds++
            }
    }
    LaunchedEffect(busy) { if (!busy) inFlight = false }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) job?.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            job?.cancel()
            if (!inFlight) recording?.file?.delete()
        }
    }
    val clip = recording
    when {
        stop != null ->
            TextButton(
                onClick = { stop?.complete(Unit) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("停止录音 · $seconds 秒")
            }
        clip != null ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    enabled = !busy,
                    onClick = {
                        if (playback.active == clip.file.path) playback.stop()
                        else playback.play(clip.file.path, clip.file) { model.showError("录音无法播放") }
                    },
                ) {
                    val playing = playback.active == clip.file.path
                    Icon(
                        if (playing) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                        contentDescription = if (playing) "停止试听" else "试听",
                    )
                }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        playback.stop()
                        clip.file.delete()
                        recording = null
                    },
                ) {
                    Text("重录")
                }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        playback.stop()
                        inFlight = true
                        onSend(clip.file) {
                            clip.file.delete()
                            recording = null
                        }
                    },
                ) {
                    Text("发送 ${(clip.duration + 999) / 1000}″")
                }
            }
        else ->
            TextButton(
                enabled = !busy,
                onClick = {
                    if (
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                    )
                        start()
                    else permission.launch(Manifest.permission.RECORD_AUDIO)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("开始录音")
            }
    }
}
