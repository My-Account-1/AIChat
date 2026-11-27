package local.aichat.feature.chat

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import local.aichat.app.ActionOrigin
import local.aichat.app.ActionTarget
import local.aichat.app.AppState
import local.aichat.app.AppViewModel
import local.aichat.app.LocalPageMedia
import local.aichat.app.imageAssets
import local.aichat.data.AccountScope
import local.aichat.data.MediaAsset
import local.aichat.ui.AssetImage
import local.aichat.data.MediaInput
import local.aichat.platform.mediaInput

private data class AttachmentAction(
    val title: String,
    val icon: ImageVector,
    val select: () -> Unit,
)

internal enum class ComposerPanel { Attachments, Stickers }

/** 导航当前活跃聊天入口，供稳定宿主核对附件回执归属。 */
internal data class ActiveChatEntry(
    val entryKey: String,
    val conversationId: String,
    val identityKey: String,
)

private data class PendingChatAttachment(
    val kind: String,
    val sessionId: String,
    val identityKey: String,
    val entryKey: String,
    val conversationId: String,
    val membershipId: String?,
    val followAfterSend: Boolean,
    val capturePath: String? = null,
)

private val PendingChatAttachmentSaver = listSaver<PendingChatAttachment?, String>(
    save = { pending ->
        if (pending == null) {
            emptyList()
        } else {
            listOf(
                pending.kind,
                pending.sessionId,
                pending.identityKey,
                pending.entryKey,
                pending.conversationId,
                pending.membershipId.orEmpty(),
                if (pending.membershipId != null) "1" else "0",
                if (pending.followAfterSend) "1" else "0",
                pending.capturePath.orEmpty(),
                if (pending.capturePath != null) "1" else "0",
            )
        }
    },
    restore = { saved ->
        if (saved.size != 10) {
            null
        } else {
            PendingChatAttachment(
                kind = saved[0],
                sessionId = saved[1],
                identityKey = saved[2],
                entryKey = saved[3],
                conversationId = saved[4],
                membershipId = if (saved[6] == "1") saved[5] else null,
                followAfterSend = saved[7] == "1",
                capturePath = if (saved[9] == "1") saved[8] else null,
            )
        }
    },
)

private const val DEFERRED_ATTACHMENT_FIELDS = 12
private const val MAX_DEFERRED_CHAT_ATTACHMENTS = 4

/** 启动未完成时暂存已返回的系统附件结果，待状态就绪后按到达顺序各消费一次。 */
private data class DeferredChatAttachment(
    val pending: PendingChatAttachment,
    val uri: String? = null,
)

private val DeferredChatAttachmentsSaver = listSaver<List<DeferredChatAttachment>, String>(
    save = { items ->
        items.flatMap { deferred ->
            val pending = deferred.pending
            listOf(
                pending.kind,
                pending.sessionId,
                pending.identityKey,
                pending.entryKey,
                pending.conversationId,
                pending.membershipId.orEmpty(),
                if (pending.membershipId != null) "1" else "0",
                if (pending.followAfterSend) "1" else "0",
                pending.capturePath.orEmpty(),
                if (pending.capturePath != null) "1" else "0",
                deferred.uri.orEmpty(),
                if (deferred.uri != null) "1" else "0",
            )
        }
    },
    restore = { saved ->
        if (saved.isEmpty() || saved.size % DEFERRED_ATTACHMENT_FIELDS != 0) {
            emptyList()
        } else {
            saved.chunked(DEFERRED_ATTACHMENT_FIELDS)
                .take(MAX_DEFERRED_CHAT_ATTACHMENTS)
                .map { entry ->
                    DeferredChatAttachment(
                        pending = PendingChatAttachment(
                            kind = entry[0],
                            sessionId = entry[1],
                            identityKey = entry[2],
                            entryKey = entry[3],
                            conversationId = entry[4],
                            membershipId = if (entry[6] == "1") entry[5] else null,
                            followAfterSend = entry[7] == "1",
                            capturePath = if (entry[9] == "1") entry[8] else null,
                        ),
                        uri = if (entry[11] == "1") entry[10] else null,
                    )
                }
        }
    },
)

private data class PendingStickerImport(
    val sessionId: String,
    val identityKey: String,
    val entryKey: String,
    val conversationId: String,
)

private val PendingStickerImportSaver = listSaver<PendingStickerImport?, String>(
    save = { pending ->
        if (pending == null) {
            emptyList()
        } else {
            listOf(pending.sessionId, pending.identityKey, pending.entryKey, pending.conversationId)
        }
    },
    restore = { saved ->
        if (saved.size != 4) null else PendingStickerImport(saved[0], saved[1], saved[2], saved[3])
    },
)

private data class DeferredStickerImport(
    val pending: PendingStickerImport,
    val uri: String,
)

private val DeferredStickerImportSaver = listSaver<DeferredStickerImport?, String>(
    save = { deferred ->
        if (deferred == null) {
            emptyList()
        } else {
            val pending = deferred.pending
            listOf(
                pending.sessionId,
                pending.identityKey,
                pending.entryKey,
                pending.conversationId,
                deferred.uri,
            )
        }
    },
    restore = { saved ->
        if (saved.size != 5) {
            null
        } else {
            DeferredStickerImport(
                pending = PendingStickerImport(saved[0], saved[1], saved[2], saved[3]),
                uri = saved[4],
            )
        }
    },
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** 挂载在导航根部的附件与表情选择器宿主，跨越聊天历史窗口重建并按入口独立追踪回调。 */
internal interface ChatAttachmentOwner {
    fun bindFollow(entryKey: String, callback: () -> Unit)
    fun unbindFollow(entryKey: String, callback: () -> Unit)
    fun pickImage(
        account: AccountScope,
        identityKey: String,
        entryKey: String,
        conversationId: String,
        membershipId: String?,
        followAfterSend: Boolean,
    )
    fun pickFile(
        account: AccountScope,
        identityKey: String,
        entryKey: String,
        conversationId: String,
        membershipId: String?,
        followAfterSend: Boolean,
    )
    fun takePhoto(
        account: AccountScope,
        identityKey: String,
        entryKey: String,
        conversationId: String,
        membershipId: String?,
        followAfterSend: Boolean,
    )
    fun importSticker(account: AccountScope, identityKey: String)
}

private class ManagedChatAttachmentOwner : ChatAttachmentOwner {
    private val followCallbacks = mutableMapOf<String, () -> Unit>()
    var onLaunchImage: (PendingChatAttachment) -> Unit = {}
    var onLaunchFile: (PendingChatAttachment) -> Unit = {}
    var onLaunchCamera: (PendingChatAttachment) -> Unit = {}
    var onLaunchSticker: (String, String) -> Unit = { _, _ -> }

    override fun bindFollow(entryKey: String, callback: () -> Unit) {
        followCallbacks[entryKey] = callback
    }

    override fun unbindFollow(entryKey: String, callback: () -> Unit) {
        if (followCallbacks[entryKey] === callback) {
            followCallbacks.remove(entryKey)
        }
    }

    fun notifyFollow(entryKey: String) {
        followCallbacks[entryKey]?.invoke()
    }

    override fun pickImage(
        account: AccountScope,
        identityKey: String,
        entryKey: String,
        conversationId: String,
        membershipId: String?,
        followAfterSend: Boolean,
    ) {
        onLaunchImage(
            PendingChatAttachment(
                kind = "image",
                sessionId = account.session.id,
                identityKey = identityKey,
                entryKey = entryKey,
                conversationId = conversationId,
                membershipId = membershipId,
                followAfterSend = followAfterSend,
            ),
        )
    }

    override fun pickFile(
        account: AccountScope,
        identityKey: String,
        entryKey: String,
        conversationId: String,
        membershipId: String?,
        followAfterSend: Boolean,
    ) {
        onLaunchFile(
            PendingChatAttachment(
                kind = "file",
                sessionId = account.session.id,
                identityKey = identityKey,
                entryKey = entryKey,
                conversationId = conversationId,
                membershipId = membershipId,
                followAfterSend = followAfterSend,
            ),
        )
    }

    override fun takePhoto(
        account: AccountScope,
        identityKey: String,
        entryKey: String,
        conversationId: String,
        membershipId: String?,
        followAfterSend: Boolean,
    ) {
        onLaunchCamera(
            PendingChatAttachment(
                kind = "image",
                sessionId = account.session.id,
                identityKey = identityKey,
                entryKey = entryKey,
                conversationId = conversationId,
                membershipId = membershipId,
                followAfterSend = followAfterSend,
            ),
        )
    }

    override fun importSticker(account: AccountScope, identityKey: String) {
        onLaunchSticker(account.session.id, identityKey)
    }
}

@Composable
internal fun rememberChatAttachmentOwner(
    model: AppViewModel,
    initialized: Boolean,
    currentActiveEntry: (AppState) -> ActiveChatEntry?,
): ChatAttachmentOwner {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val activity = remember(context) { context.findActivity() }
    val latestCurrentActiveEntry by rememberUpdatedState(currentActiveEntry)
    val owner = remember { ManagedChatAttachmentOwner() }
    var pendingImage by rememberSaveable(stateSaver = PendingChatAttachmentSaver) {
        mutableStateOf<PendingChatAttachment?>(null)
    }
    var pendingFile by rememberSaveable(stateSaver = PendingChatAttachmentSaver) {
        mutableStateOf<PendingChatAttachment?>(null)
    }
    var pendingCamera by rememberSaveable(stateSaver = PendingChatAttachmentSaver) {
        mutableStateOf<PendingChatAttachment?>(null)
    }
    var deferredAttachments by rememberSaveable(stateSaver = DeferredChatAttachmentsSaver) {
        mutableStateOf<List<DeferredChatAttachment>>(emptyList())
    }
    var pendingSticker by rememberSaveable(stateSaver = PendingStickerImportSaver) {
        mutableStateOf<PendingStickerImport?>(null)
    }
    var deferredSticker by rememberSaveable(stateSaver = DeferredStickerImportSaver) {
        mutableStateOf<DeferredStickerImport?>(null)
    }

    fun deleteCaptureFile(path: String?) {
        path?.let { File(it).delete() }
    }

    fun validatedAttachmentAccount(pending: PendingChatAttachment): AccountScope? {
        val liveState = model.state.value
        val liveAccount = liveState.accountScope ?: return null
        val currentEntry = latestCurrentActiveEntry(liveState) ?: return null
        if (
            !liveState.initialized ||
            !liveState.signedIn ||
            liveState.identityKey != pending.identityKey ||
            liveAccount.session.id != pending.sessionId ||
            !model.isCurrentAccount(liveAccount)
        ) return null
        if (
            currentEntry.entryKey != pending.entryKey ||
            currentEntry.conversationId != pending.conversationId ||
            currentEntry.identityKey != pending.identityKey
        ) return null
        val liveAccess = liveState.chat.historyAccess[pending.conversationId] ?: return null
        if (!liveAccess.canSend || liveAccess.generation != pending.membershipId) return null
        return liveAccount
    }

    fun enqueueChatAttachment(
        pending: PendingChatAttachment,
        source: () -> MediaInput,
        cleanup: () -> Unit = {},
    ) {
        val liveAccount = validatedAttachmentAccount(pending)
        if (liveAccount == null) {
            cleanup()
            return
        }
        model.queueMedia(
            account = liveAccount,
            conversationId = pending.conversationId,
            membershipId = pending.membershipId,
            kind = pending.kind,
            source = source,
            settled = { saved ->
                if (saved && pending.followAfterSend) {
                    owner.notifyFollow(pending.entryKey)
                }
            },
            cleanup = cleanup,
        )
    }

    fun deliverAttachment(pending: PendingChatAttachment, uri: String?) {
        val path = pending.capturePath
        if (path != null) {
            val file = File(path)
            val cleaned = AtomicBoolean(false)
            fun deleteCaptureOnce() {
                if (cleaned.compareAndSet(false, true)) file.delete()
            }
            enqueueChatAttachment(
                pending = pending,
                source = { MediaInput("照片.jpg", file.length(), file::inputStream) },
                cleanup = ::deleteCaptureOnce,
            )
            return
        }
        val parsedUri = uri?.let(Uri::parse) ?: return
        val fallbackName = if (pending.kind == "file") "文件.txt" else "图片.png"
        enqueueChatAttachment(
            pending = pending,
            source = { mediaInput(resolver, parsedUri, fallbackName) },
        )
    }

    fun handleAttachmentResult(pending: PendingChatAttachment, uri: String?) {
        if (!model.state.value.initialized) {
            val item = DeferredChatAttachment(pending = pending, uri = uri)
            if (item in deferredAttachments) return
            if (deferredAttachments.size >= MAX_DEFERRED_CHAT_ATTACHMENTS) {
                val capturePath = pending.capturePath
                if (capturePath != null && deferredAttachments.none { it.pending.capturePath == capturePath }) {
                    deleteCaptureFile(capturePath)
                }
                return
            }
            deferredAttachments = deferredAttachments + item
            return
        }
        deliverAttachment(pending = pending, uri = uri)
    }

    fun validatedStickerAccount(pending: PendingStickerImport): AccountScope? {
        val liveState = model.state.value
        val liveAccount = liveState.accountScope ?: return null
        val currentEntry = latestCurrentActiveEntry(liveState) ?: return null
        if (
            !liveState.initialized ||
            !liveState.signedIn ||
            liveState.identityKey != pending.identityKey ||
            liveAccount.session.id != pending.sessionId ||
            !model.isCurrentAccount(liveAccount)
        ) return null
        if (
            currentEntry.entryKey != pending.entryKey ||
            currentEntry.conversationId != pending.conversationId ||
            currentEntry.identityKey != pending.identityKey
        ) return null
        return liveAccount
    }

    fun deliverSticker(pending: PendingStickerImport, uri: String) {
        val liveAccount = validatedStickerAccount(pending) ?: return
        val origin = ActionOrigin(entryKey = pending.entryKey) { validatedStickerAccount(pending) === liveAccount }
        val parsedUri = Uri.parse(uri)
        model.importSticker(origin = origin, account = liveAccount) { mediaInput(resolver, parsedUri, "表情.png") }
    }

    fun handleStickerResult(pending: PendingStickerImport, uri: String) {
        if (!model.state.value.initialized) {
            deferredSticker = DeferredStickerImport(pending = pending, uri = uri)
            return
        }
        deliverSticker(pending = pending, uri = uri)
    }

    LaunchedEffect(initialized, deferredAttachments) {
        if (!initialized || !model.state.value.initialized) return@LaunchedEffect
        val pending = deferredAttachments
        if (pending.isEmpty()) return@LaunchedEffect
        deferredAttachments = emptyList()
        pending.forEach { deferred ->
            deliverAttachment(pending = deferred.pending, uri = deferred.uri)
        }
    }

    LaunchedEffect(initialized, deferredSticker) {
        if (!initialized || !model.state.value.initialized) return@LaunchedEffect
        val deferred = deferredSticker ?: return@LaunchedEffect
        deferredSticker = null
        deliverSticker(pending = deferred.pending, uri = deferred.uri)
    }

    val images = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val pending = pendingImage ?: return@rememberLauncherForActivityResult
        pendingImage = null
        if (uri == null) return@rememberLauncherForActivityResult
        handleAttachmentResult(pending = pending, uri = uri.toString())
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pending = pendingFile ?: return@rememberLauncherForActivityResult
        pendingFile = null
        if (uri == null) return@rememberLauncherForActivityResult
        handleAttachmentResult(pending = pending, uri = uri.toString())
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pending = pendingSticker ?: return@rememberLauncherForActivityResult
        pendingSticker = null
        if (uri == null) return@rememberLauncherForActivityResult
        handleStickerResult(pending = pending, uri = uri.toString())
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val pending = pendingCamera ?: return@rememberLauncherForActivityResult
        pendingCamera = null
        val path = pending.capturePath ?: return@rememberLauncherForActivityResult
        if (!success) {
            deleteCaptureFile(path)
            return@rememberLauncherForActivityResult
        }
        handleAttachmentResult(pending = pending, uri = null)
    }

    SideEffect {
        owner.onLaunchImage = { request ->
            if (
                pendingImage == null &&
                deferredAttachments.isEmpty() &&
                validatedAttachmentAccount(request) != null
            ) {
                pendingImage = request
                try {
                    images.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (_: ActivityNotFoundException) {
                    pendingImage = null
                    model.showError("没有可用的图片选择器")
                }
            }
        }
        owner.onLaunchFile = { request ->
            if (
                pendingFile == null &&
                deferredAttachments.isEmpty() &&
                validatedAttachmentAccount(request) != null
            ) {
                pendingFile = request
                try {
                    files.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    pendingFile = null
                    model.showError("没有可用的文件选择器")
                }
            }
        }
        owner.onLaunchCamera = { request ->
            if (
                pendingCamera == null &&
                deferredAttachments.isEmpty() &&
                validatedAttachmentAccount(request) != null
            ) {
                val folder = File(context.cacheDir, "captures").apply { mkdirs() }
                var file: File? = null
                try {
                    file = File.createTempFile("camera-", ".jpg", folder)
                    val address = FileProvider.getUriForFile(context, context.packageName + ".attachments", file)
                    pendingCamera = request.copy(capturePath = file.path)
                    camera.launch(address)
                } catch (_: ActivityNotFoundException) {
                    pendingCamera = null
                    file?.delete()
                    model.showError("没有可用的相机")
                } catch (_: IOException) {
                    pendingCamera = null
                    file?.delete()
                    model.showError("无法保存拍摄的照片")
                } catch (_: IllegalArgumentException) {
                    pendingCamera = null
                    file?.delete()
                    model.showError("无法保存拍摄的照片")
                }
            }
        }
        owner.onLaunchSticker = { sessionId, identityKey ->
            val currentEntry = latestCurrentActiveEntry(model.state.value)
            val request = currentEntry?.let {
                PendingStickerImport(
                    sessionId = sessionId,
                    identityKey = identityKey,
                    entryKey = it.entryKey,
                    conversationId = it.conversationId,
                )
            }
            if (
                request != null &&
                pendingSticker == null &&
                deferredSticker == null &&
                !model.state.value.isBusy(ActionTarget.Stickers) &&
                validatedStickerAccount(request) != null
            ) {
                pendingSticker = request
                try {
                    import.launch(arrayOf("image/*"))
                } catch (_: ActivityNotFoundException) {
                    pendingSticker = null
                    model.showError("没有可用的文件选择器")
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            // 仅在 Activity 明确退出时清理未移交的临时照片，避免配置变更、系统重建误删或干扰已入队文件。
            if (activity?.isFinishing == true) {
                val pending = pendingCamera
                if (pending != null) {
                    pendingCamera = null
                    deleteCaptureFile(pending.capturePath)
                }
                val deferred = deferredAttachments
                if (deferred.isNotEmpty()) {
                    deferredAttachments = emptyList()
                    deferred.forEach { deleteCaptureFile(it.pending.capturePath) }
                }
            }
        }
    }
    return owner
}

@Composable
internal fun ChatMediaPanels(
    panel: ComposerPanel?,
    close: () -> Unit,
    model: AppViewModel,
    personal: List<MediaAsset>,
    busy: Boolean,
    importingSticker: Boolean,
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickFile: () -> Unit,
    onImportSticker: () -> Unit,
    sendSticker: (MediaAsset) -> Unit,
) {
    if (panel == null) return
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)) {
        HorizontalDivider(thickness = 0.5.dp)
        when (panel) {
            ComposerPanel.Attachments -> {
                val actions = listOf(
                    AttachmentAction("相册", Icons.Outlined.Image) {
                        close()
                        onPickImage()
                    },
                    AttachmentAction("拍照", Icons.Outlined.PhotoCamera) {
                        close()
                        onTakePhoto()
                    },
                    AttachmentAction("文件", Icons.AutoMirrored.Outlined.InsertDriveFile) {
                        close()
                        onPickFile()
                    },
                )
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 16.dp, bottom = 20.dp)) {
                    actions.forEach { item ->
                        Column(
                            Modifier.width(82.dp).clickable(enabled = !busy, role = Role.Button, onClick = item.select),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                Modifier.size(54.dp).background(
                                    MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp),
                                ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(item.icon, contentDescription = null, modifier = Modifier.size(26.dp))
                            }
                            Text(item.title, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            ComposerPanel.Stickers -> StickerPicker(
                model = model,
                personal = personal,
                busy = busy,
                importing = importingSticker,
                add = onImportSticker,
                send = { asset ->
                    sendSticker(asset)
                    close()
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
    importing: Boolean,
    add: () -> Unit,
    send: (MediaAsset) -> Unit,
) {
    val account = LocalPageMedia.current.account ?: return
    var tab by remember { mutableIntStateOf(0) }
    var catalog by remember(account) { mutableStateOf(emptyList<MediaAsset>()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(account, refresh) {
        loading = true
        failed = false
        try {
            catalog = model.stickerCatalog(account = account)
        } catch (_: IOException) {
            failed = true
        } finally {
            loading = false
        }
    }
    PrimaryTabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("我的表情") })
        Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("公共表情") })
    }
    val items =
        if (tab == 0) (personal + catalog.filterNot { it.public }).distinctBy { it.id }
        else catalog.filter { it.public }
    if (loading || importing) LinearProgressIndicator(Modifier.fillMaxWidth())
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
            modifier = Modifier.fillMaxWidth().height(190.dp),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (tab == 0)
                item {
                    Column(
                        Modifier.height(66.dp).clip(RoundedCornerShape(10.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
                            .clickable(enabled = !busy && !importing, role = Role.Button, onClick = add),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null)
                        Text("添加", style = MaterialTheme.typography.labelMedium)
                    }
                }
            items(items, key = { it.id }) { asset ->
                AssetImage(
                    asset,
                    model.imageAssets(),
                    Modifier.height(66.dp).clickable(enabled = !busy) { send(asset) },
                    bound = 192,
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
}
