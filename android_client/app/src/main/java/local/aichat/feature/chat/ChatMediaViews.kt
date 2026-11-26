package local.aichat.feature.chat

import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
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
import local.aichat.app.LocalPageMedia
import local.aichat.app.imageAssets
import local.aichat.data.AccountScope
import local.aichat.data.ApiException
import local.aichat.data.DeviceCredentialLost
import local.aichat.data.MediaAsset
import local.aichat.data.SessionChanged
import local.aichat.ui.AssetImage

private fun IOException.isRootSessionFailure(): Boolean =
    this is SessionChanged || this is DeviceCredentialLost || (this is ApiException && status == 401)

/** 每个会话只保留一条正在播放的录音。 */
internal class VoicePlayback(private val scope: CoroutineScope) {
    var active by mutableStateOf<String?>(null)
        private set

    private var player: MediaPlayer? = null
    private var download: Job? = null
    private var token: Long = 0L

    fun toggle(
        id: String,
        load: suspend () -> File,
        canPlay: () -> Boolean = { true },
        failed: () -> Unit,
    ) {
        val wasActive = active == id
        stop()
        if (wasActive || !canPlay()) return
        val requestToken = ++token
        active = id
        download = scope.launch {
            try {
                val file = load()
                currentCoroutineContext().ensureActive()
                if (token != requestToken || !canPlay()) {
                    if (token == requestToken) stop()
                    return@launch
                }
                open(file = file, requestToken = requestToken, canPlay = canPlay, failed = failed)
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (token != requestToken) return@launch
                stop()
                if (canPlay() && !error.isRootSessionFailure()) failed()
            }
        }
    }

    private fun open(
        file: File,
        requestToken: Long,
        canPlay: () -> Boolean,
        failed: () -> Unit,
    ) {
        if (token != requestToken || !canPlay()) {
            if (token == requestToken) stop()
            return
        }
        val next = MediaPlayer()
        player = next
        try {
            next.setDataSource(file.path)
            next.setOnPreparedListener { source ->
                if (player !== source || token != requestToken) return@setOnPreparedListener
                if (!canPlay()) {
                    stop()
                    return@setOnPreparedListener
                }
                try {
                    source.start()
                } catch (_: IllegalStateException) {
                    if (player === source && token == requestToken) {
                        stop()
                        if (canPlay()) failed()
                    }
                }
            }
            next.setOnCompletionListener { source ->
                if (player === source && token == requestToken) stop()
            }
            next.setOnErrorListener { source, _, _ ->
                if (player === source && token == requestToken) {
                    stop()
                    if (canPlay()) failed()
                }
                true
            }
            next.prepareAsync()
        } catch (_: IOException) {
            if (player === next && token == requestToken) {
                stop()
                if (canPlay()) failed()
            }
        } catch (_: IllegalStateException) {
            if (player === next && token == requestToken) {
                stop()
                if (canPlay()) failed()
            }
        }
    }

    fun stop() {
        token++
        download?.cancel()
        download = null
        player?.let { current ->
            current.setOnPreparedListener(null)
            current.setOnCompletionListener(null)
            current.setOnErrorListener(null)
            current.release()
        }
        player = null
        active = null
    }
}

@Composable
internal fun rememberVoicePlayback(): VoicePlayback {
    val scope = rememberCoroutineScope()
    val playback = remember(scope) { VoicePlayback(scope) }
    val account = LocalPageMedia.current.account
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(account, playback) {
        onDispose { playback.stop() }
    }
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
internal fun ChatAttachment(
    messageId: String,
    asset: MediaAsset,
    model: AppViewModel,
    playback: VoicePlayback,
    preview: (MediaAsset) -> Unit,
) {
    val account = LocalPageMedia.current.account ?: return
    when (asset.kind) {
        "image",
        "sticker" -> {
            val size = if (asset.kind == "sticker") Modifier.size(110.dp) else Modifier
            AssetImage(
                asset,
                model.imageAssets(),
                size.clip(RoundedCornerShape(8.dp)).clickable { preview(asset) },
                fitPhoto = asset.kind == "image",
            )
        }
        "file" -> FileMessage(asset, model, account)
        "voice" -> {
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            val latestAccount by rememberUpdatedState(account)
            val playing = playback.active == messageId
            Row(
                Modifier.widthIn(min = (72 + (asset.durationMs / 1000).coerceIn(0L, 26L) * 4).toInt().dp).heightIn(min = 40.dp).clickable {
                    playback.toggle(
                        id = messageId,
                        load = { model.assetFile(account = account, asset = asset) },
                        canPlay = {
                            latestAccount === account &&
                                model.isCurrentAccount(account) &&
                                lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        },
                    ) {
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

/** 使用明确的服务端类型，通用类型交由 FileProvider 根据实际文件判断。 */
internal fun attachmentViewIntent(uri: Uri, mime: String): Intent {
    val explicitType = mime.trim().takeUnless {
        it.isEmpty() || '*' in it || it.equals("application/octet-stream", ignoreCase = true)
    }
    return Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, explicitType)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

@Composable
private fun FileMessage(asset: MediaAsset, model: AppViewModel, account: AccountScope) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val latestAccount by rememberUpdatedState(account)
    val latestAssetId by rememberUpdatedState(asset.id)
    var opening by remember { mutableStateOf(false) }
    var requestToken by remember { mutableLongStateOf(0L) }
    var openingJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(account, asset.id) {
        onDispose {
            requestToken++
            openingJob?.cancel()
            openingJob = null
            opening = false
        }
    }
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
            val token = ++requestToken
            opening = true
            fun isCurrentRequest(): Boolean =
                token == requestToken &&
                    latestAccount === account &&
                    latestAssetId == asset.id &&
                    model.isCurrentAccount(account) &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            openingJob = scope.launch {
                try {
                    val file = model.assetFile(account = account, asset = asset)
                    currentCoroutineContext().ensureActive()
                    if (!isCurrentRequest()) return@launch
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.attachments",
                        file,
                        asset.name,
                    )
                    if (!isCurrentRequest()) return@launch
                    context.startActivity(attachmentViewIntent(uri = uri, mime = asset.mime))
                } catch (_: ActivityNotFoundException) {
                    if (isCurrentRequest()) model.showError("没有可打开此文件的应用")
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (isCurrentRequest() && !error.isRootSessionFailure()) {
                        model.showError("文件加载失败")
                    }
                } finally {
                    if (token == requestToken) {
                        openingJob = null
                        opening = false
                    }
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
