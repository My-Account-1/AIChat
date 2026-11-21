package local.aichat.feature.chat

import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.MediaAsset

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
    crop: Boolean = false,
) {
    val identity by remember(model) { model.state.map { it.identityKey }.distinctUntilChanged() }
        .collectAsState(initial = "")
    var source by remember(identity, asset.id, bound) { mutableStateOf<File?>(null) }
    var ratio by remember(identity, asset.id) { mutableFloatStateOf(1f) }
    val context = LocalContext.current
    var failed by remember(asset.id, bound) { mutableStateOf(false) }
    var retryable by remember(asset.id, bound) { mutableStateOf(false) }
    var attempt by remember(asset.id, bound) { mutableIntStateOf(0) }
    val connected by remember(model) { model.state.map { it.connected }.distinctUntilChanged() }
        .collectAsState(initial = false)
    LaunchedEffect(connected) {
        if (connected && retryable) attempt++
    }
    LaunchedEffect(identity, asset.id, asset.status, bound, model, attempt) {
        if (identity.isEmpty()) return@LaunchedEffect
        failed = false
        retryable = false
        try {
            source = model.assetFile(asset)
        } catch (error: IOException) {
            failed = true
            retryable = error !is ApiException || error.status in 500..599 || error.status == 429
        }
    }
    val sizing = if (fitPhoto) {
        val width = if (ratio >= 1f) 188.dp else (180 * ratio).coerceAtLeast(64f).dp
        val height = if (ratio >= 1f) (188 / ratio).coerceAtLeast(60f).dp else 180.dp
        Modifier.size(width, height)
    } else Modifier
    Box(sizing.then(modifier), contentAlignment = Alignment.Center) {
        val file = source
        if (file != null && !failed) {
            val request = remember(context, file, bound) {
                ImageRequest.Builder(context)
                    .data(file)
                    .size(bound)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = if (asset.kind == "sticker") asset.description.ifBlank { asset.name } else "图片",
                modifier = Modifier.fillMaxSize(),
                contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
                onSuccess = {
                    val image = it.result.image
                    ratio = image.width.toFloat() / image.height
                },
                onError = { failed = true },
            )
        } else if (failed && retryable) {
            IconButton(onClick = { attempt++ }) {
                Icon(Icons.Outlined.Refresh, contentDescription = "重新加载图片")
            }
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
        "file" -> FileMessage(asset, model)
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
private fun FileMessage(asset: MediaAsset, model: AppViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var opening by remember(asset.id) { mutableStateOf(false) }
    val fileType = when (asset.name.substringAfterLast('.', "").lowercase()) {
        "doc", "docx" -> "DOC"
        "xls", "xlsx", "csv" -> "表格"
        "ppt", "pptx" -> "PPT"
        "pdf" -> "PDF"
        "txt", "md" -> "文本"
        "zip", "rar", "7z" -> "压缩"
        else -> null
    }
    Row(
        Modifier.widthIn(max = 236.dp).heightIn(min = 52.dp).clickable(enabled = !opening) {
            opening = true
            scope.launch {
                try {
                    val file = model.assetFile(asset)
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.attachments",
                        file,
                        asset.name,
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
                    opening = false
                }
            }
        },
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
                android.text.format.Formatter.formatShortFileSize(context, asset.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (asset.processing) {
                "processing" -> Text("解析中…", style = MaterialTheme.typography.bodySmall)
                "failed" -> Text("解析失败", style = MaterialTheme.typography.bodySmall)
            }
        }
        Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
            if (opening) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            } else if (fileType != null) {
                val colors = MaterialTheme.colorScheme
                Box(
                    Modifier.fillMaxSize().background(colors.tertiaryContainer, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        fileType,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onTertiaryContainer,
                        maxLines = 1,
                    )
                }
            } else {
                Icon(
                    Icons.AutoMirrored.Outlined.InsertDriveFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
internal fun ImagePreview(
    asset: MediaAsset,
    model: AppViewModel,
    gallery: List<MediaAsset> = listOf(asset),
    dismiss: () -> Unit,
) {
    val pager = rememberPagerState(initialPage = gallery.indexOf(asset), pageCount = { gallery.size })
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color(0xFF131718))) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = dismiss) {
                    Icon(Icons.Outlined.Close, contentDescription = "关闭预览", tint = Color.White)
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    if (gallery.size > 1) Text("${pager.currentPage + 1} / ${gallery.size}", color = Color.White)
                }
                Spacer(Modifier.width(48.dp))
            }
            HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth()) { index ->
                ChatAssetImage(gallery[index], model, Modifier.fillMaxSize(), bound = 1800)
            }
        }
    }
}
