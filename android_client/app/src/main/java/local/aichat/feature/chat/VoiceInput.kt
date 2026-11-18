package local.aichat.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import local.aichat.platform.recordVoice

private class VoiceCapture {
    val stopped = CompletableDeferred<Unit>()
    val send = CompletableDeferred<Boolean>()
    fun release(confirmed: Boolean) {
        send.complete(confirmed)
        stopped.complete(Unit)
    }
}

/** 手势释放决定录音去向，保留上传失败的录音以供重试。 */
@Composable
internal fun ChatVoiceInput(
    model: AppViewModel,
    busy: Boolean,
    maxSeconds: Int,
    onSend: (File, (Boolean) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var capture by remember { mutableStateOf<VoiceCapture?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var retry by remember { mutableStateOf<File?>(null) }
    var uploading by remember { mutableStateOf(false) }
    var attached by remember { mutableStateOf(true) }
    var cancelling by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) model.showError("录音需要麦克风权限")
    }

    fun upload(file: File) {
        uploading = true
        onSend(file) { sent ->
            uploading = false
            if (sent || !attached) {
                file.delete()
                retry = null
            } else retry = file
        }
    }
    fun start() {
        if (busy || capture != null || retry != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val current = VoiceCapture()
        capture = current
        cancelling = false
        seconds = 0
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        job = scope.launch {
            var file: File? = null
            var handedOff = false
            try {
                val recording = File.createTempFile("recording-", ".wav", context.cacheDir)
                file = recording
                val duration = recordVoice(recording, current.stopped, maxSeconds)
                if (current.send.await()) {
                    if (duration >= 250) {
                        handedOff = true
                        upload(recording)
                    } else model.showError("说话时间太短")
                }
            } catch (_: SecurityException) {
                model.showError("录音需要麦克风权限")
            } catch (_: IOException) {
                model.showError("无法录音")
            } catch (_: IllegalStateException) {
                model.showError("麦克风暂不可用")
            } finally {
                if (!handedOff) file?.delete()
                capture = null
                cancelling = false
            }
        }
    }

    val begin by rememberUpdatedState<() -> Unit>({ start() })
    val release by rememberUpdatedState<(Boolean) -> Unit>({ capture?.release(it) })
    val canPress by rememberUpdatedState(!busy && !uploading && retry == null)
    LaunchedEffect(capture) {
        if (capture != null) while (seconds < maxSeconds) {
            delay(1000)
            seconds++
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) job?.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            attached = false
            lifecycle.removeObserver(observer)
            job?.cancel()
            if (!uploading) retry?.delete()
        }
    }

    val pending = retry
    if (pending != null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            TextButton(enabled = !busy, onClick = {
                pending.delete()
                retry = null
            }) { Text("删除") }
            TextButton(enabled = !busy, onClick = { upload(pending) }) { Text("重试") }
        }
        return
    }
    Box(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .background(
                when {
                    cancelling -> MaterialTheme.colorScheme.errorContainer
                    capture != null -> MaterialTheme.colorScheme.secondaryContainer
                    else -> MaterialTheme.colorScheme.surface
                },
                RoundedCornerShape(10.dp),
            )
            .pointerInput(Unit) {
                val cancelDistance = 64.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!canPress) return@awaitEachGesture
                    down.consume()
                    begin()
                    var released = false
                    try {
                        do {
                            val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (pointer.isConsumed) break
                            cancelling = down.position.y - pointer.position.y >= cancelDistance
                            if (!pointer.pressed) {
                                release(!cancelling)
                                released = true
                            }
                            pointer.consume()
                        } while (!released)
                    } finally {
                        if (!released) release(false)
                        cancelling = false
                    }
                }
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (canPress) {
                    onClick(label = if (capture == null) "开始录音" else "发送录音") {
                        if (capture == null) begin() else release(true)
                        true
                    }
                    if (capture != null) customActions = listOf(CustomAccessibilityAction("取消录音") {
                        release(false)
                        true
                    })
                } else disabled()
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(when {
                uploading -> "正在发送…"
                cancelling -> "松开取消"
                capture != null -> "松开发送 · $seconds 秒"
                else -> "按住说话"
            }, style = MaterialTheme.typography.titleSmall)
            if (capture != null && !cancelling) Text("上滑取消", style = MaterialTheme.typography.labelSmall)
        }
    }
}
