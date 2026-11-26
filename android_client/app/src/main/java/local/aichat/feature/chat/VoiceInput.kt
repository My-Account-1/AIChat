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
import local.aichat.data.HistoryAccess
import local.aichat.platform.recordVoice

private class VoiceCapture {
    val stopped = CompletableDeferred<Unit>()
    val send = CompletableDeferred<Boolean>()
    fun release(confirmed: Boolean) {
        send.complete(confirmed)
        stopped.complete(Unit)
    }
}

/** 从录音结束到入队确认期间，由当前会话的发送范围持有原文件。 */
internal class VoiceSubmission {
    var retry by mutableStateOf<File?>(null)
        private set
    private var inFlight by mutableStateOf<File?>(null)
    val uploading get() = inFlight != null
    private var left = false

    /** 新录音和重试都在交出原文件前取得唯一的入队位置。 */
    fun enqueue(file: File, send: (File, (Boolean) -> Unit) -> Unit): Boolean {
        if (left || uploading || (retry != null && retry != file)) return false
        inFlight = file
        send(file) { saved ->
            if (saved || left) {
                file.delete()
                retry = null
            } else {
                retry = file
            }
            inFlight = null
        }
        return true
    }

    fun retry(file: File, send: (File, (Boolean) -> Unit) -> Unit) {
        if (retry == file) enqueue(file, send)
    }

    fun delete(file: File) {
        if (!uploading && retry == file) {
            file.delete()
            retry = null
        }
    }

    fun leave() {
        left = true
        if (!uploading) retry?.delete()
        retry = null
    }
}

@Composable
internal fun rememberVoiceSubmission(
    account: String,
    conversation: String?,
    access: HistoryAccess?,
): VoiceSubmission {
    val sendAccess = access?.takeIf { it.canSend }
    val writableConversation = conversation.takeIf { sendAccess != null }
    val submission = remember(account, writableConversation, sendAccess?.generation) { VoiceSubmission() }
    DisposableEffect(submission) {
        onDispose(submission::leave)
    }
    return submission
}

/** 手势释放决定录音去向，保留入队失败的录音以供重试。 */
@Composable
internal fun ChatVoiceInput(
    model: AppViewModel,
    submission: VoiceSubmission,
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
    var cancelling by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) model.showError("录音需要麦克风权限")
    }

    fun start() {
        if (busy || submission.uploading || capture != null || submission.retry != null) return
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
                        handedOff = submission.enqueue(recording, onSend)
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
    val canPress by rememberUpdatedState(!busy && !submission.uploading && submission.retry == null)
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
            lifecycle.removeObserver(observer)
            job?.cancel()
        }
    }

    val pending = submission.retry
    if (pending != null) {
        val canAct = !busy && !submission.uploading
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            TextButton(enabled = canAct, onClick = { submission.delete(pending) }) { Text("删除") }
            TextButton(enabled = canAct, onClick = { submission.retry(pending, onSend) }) { Text("重试") }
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
                submission.uploading -> "正在发送…"
                cancelling -> "松开取消"
                capture != null -> "松开发送 · $seconds 秒"
                else -> "按住说话"
            }, style = MaterialTheme.typography.titleSmall)
            if (capture != null && !cancelling) Text("上滑取消", style = MaterialTheme.typography.labelSmall)
        }
    }
}
