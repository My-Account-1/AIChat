package local.aichat.feature.chat

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.widget.ImageView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.aichat.app.AppViewModel
import local.aichat.data.MediaAsset
import local.aichat.platform.mediaDrawable

/** 每个会话只保留一条正在播放的录音。 */
internal class VoicePlayback(private val scope: CoroutineScope) {
    var active by mutableStateOf<String?>(null)
        private set

    private var player: MediaPlayer? = null
    private var download: Job? = null

    fun toggle(id: String, load: suspend () -> File, failed: () -> Unit) {
        val wasActive = active == id
        stop()
        if (wasActive) return
        active = id
        download = scope.launch {
            try {
                open(load(), failed)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                stop()
                failed()
            }
        }
    }

    private fun open(file: File, failed: () -> Unit) {
        val next = MediaPlayer()
        player = next
        try {
            next.setDataSource(file.path)
            next.setOnPreparedListener { if (player === it) it.start() }
            next.setOnCompletionListener { if (player === it) stop() }
            next.setOnErrorListener { source, _, _ ->
                if (player === source) {
                    stop()
                    failed()
                }
                true
            }
            next.prepareAsync()
        } catch (_: IOException) {
            stop()
            failed()
        }
    }

    fun stop() {
        download?.cancel()
        download = null
        player?.release()
        player = null
        active = null
    }
}

@Composable
internal fun rememberVoicePlayback(): VoicePlayback {
    val scope = rememberCoroutineScope()
    val playback = remember(scope) { VoicePlayback(scope) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, playback) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) playback.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            playback.stop()
        }
    }
    return playback
}

@Composable
internal fun ChatAssetImage(
    asset: MediaAsset,
    model: AppViewModel,
    modifier: Modifier,
    bound: Int = 540,
    fitPhoto: Boolean = false,
) {
    var drawable by remember(asset.id, bound) { mutableStateOf<Drawable?>(null) }
    var failed by remember(asset.id, bound) { mutableStateOf(false) }
    LaunchedEffect(asset.id, bound, model) {
        try {
            val file = model.assetFile(asset)
            drawable = withContext(Dispatchers.IO) { mediaDrawable(file, bound) }
            failed = drawable == null
        } catch (_: IOException) {
            failed = true
        }
    }
    val sizing = if (fitPhoto) {
        val ratio = drawable?.let { it.intrinsicWidth.toFloat() / it.intrinsicHeight } ?: 1f
        val width = if (ratio >= 1f) 188.dp else (180 * ratio).coerceAtLeast(64f).dp
        val height = if (ratio >= 1f) (188 / ratio).coerceAtLeast(60f).dp else 180.dp
        Modifier.size(width, height)
    } else Modifier
    Box(sizing.then(modifier), contentAlignment = Alignment.Center) {
        val loaded = drawable
        if (loaded != null) {
            AndroidView(
                factory = { context ->
                    ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                },
                modifier = Modifier.fillMaxSize(),
                update = { view ->
                    if (view.drawable !== loaded) {
                        view.setImageDrawable(loaded)
                        (loaded as? Animatable)?.start()
                    }
                    view.contentDescription =
                        if (asset.kind == "sticker") asset.description.ifBlank { asset.name }
                        else "图片"
                },
            )
            DisposableEffect(loaded) { onDispose { (loaded as? Animatable)?.stop() } }
        } else {
            Icon(
                if (failed) Icons.Outlined.BrokenImage else Icons.Outlined.Image,
                contentDescription = if (failed) "图片加载失败" else "正在加载图片",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ChatAttachment(
    messageId: String,
    asset: MediaAsset,
    model: AppViewModel,
    playback: VoicePlayback,
    preview: (MediaAsset) -> Unit,
) {
    when (asset.kind) {
        "image",
        "sticker" -> {
            val size = if (asset.kind == "sticker") Modifier.size(110.dp) else Modifier
            ChatAssetImage(
                asset,
                model,
                size.clip(RoundedCornerShape(8.dp)).clickable { preview(asset) },
                fitPhoto = asset.kind == "image",
            )
        }
        "file" ->
            Row(
                Modifier.widthIn(max = 236.dp).heightIn(min = 52.dp).clickable { preview(asset) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        asset.name,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        android.text.format.Formatter.formatShortFileSize(
                            LocalContext.current,
                            asset.size,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when (asset.processing) {
                        "processing" -> Text("解析中…", style = MaterialTheme.typography.bodySmall)
                        "failed" -> Text("解析失败", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Icon(
                    Icons.AutoMirrored.Outlined.InsertDriveFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp),
                )
            }
        "voice" -> {
            val playing = playback.active == messageId
            Row(
                Modifier.widthIn(min = (72 + (asset.durationMs / 1000).coerceIn(0L, 26L) * 4).toInt().dp).heightIn(min = 40.dp).clickable {
                    playback.toggle(messageId, load = { model.assetFile(asset) }) {
                        model.showError("无法播放语音")
                    }
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    if (playing) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.VolumeUp,
                    contentDescription = if (playing) "停止播放" else "播放语音",
                )
                Text(
                    "${(asset.durationMs + 999) / 1000}″",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            val description =
                when (asset.processing) {
                    "processing" -> "转写中…"
                    "failed" -> "转写失败"
                    else -> asset.mediaText
                }
            if (description.isNotBlank())
                Text(description, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun AttachmentPreview(asset: MediaAsset, model: AppViewModel, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(asset.id) { mutableStateOf(false) }
    val save =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri ->
            if (uri != null)
                scope.launch {
                    busy = true
                    try {
                        val file = model.assetFile(asset)
                        withContext(Dispatchers.IO) {
                            val output =
                                context.contentResolver.openOutputStream(uri) ?: throw IOException()
                            output.use { stream -> file.inputStream().use { it.copyTo(stream) } }
                        }
                        dismiss()
                    } catch (_: IOException) {
                        model.showError("文件保存失败")
                    } finally {
                        busy = false
                    }
                }
        }
    if (asset.kind == "file") {
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(asset.name, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            text = { Text(android.text.format.Formatter.formatShortFileSize(context, asset.size)) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { save.launch(asset.name) }) { Text("保存文件") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val file = model.assetFile(asset)
                                val uri =
                                    FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.attachments",
                                        file,
                                    )
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW)
                                        .setDataAndType(uri, asset.mime)
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                )
                            } catch (_: ActivityNotFoundException) {
                                model.showError("没有可打开此文件的应用")
                            } catch (_: IOException) {
                                model.showError("文件加载失败")
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) {
                    Text("打开文件")
                }
            },
        )
    } else {
        Dialog(onDismissRequest = dismiss) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                ChatAssetImage(asset, model, Modifier.fillMaxWidth().height(360.dp), bound = 1800)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = dismiss) { Text("关闭") }
                }
            }
        }
    }
}
