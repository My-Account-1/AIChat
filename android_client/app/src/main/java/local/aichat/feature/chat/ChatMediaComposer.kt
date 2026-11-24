package local.aichat.feature.chat

import android.content.ActivityNotFoundException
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import local.aichat.app.AppViewModel
import local.aichat.app.LocalPageMedia
import local.aichat.app.imageAssets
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

@Composable
internal fun ChatMediaPanels(
    panel: ComposerPanel?,
    close: () -> Unit,
    model: AppViewModel,
    personal: List<MediaAsset>,
    busy: Boolean,
    upload: (String, () -> MediaInput, (Boolean) -> Unit) -> Unit,
    sendSticker: (MediaAsset) -> Unit,
) {
    val account = LocalPageMedia.current.account ?: return
    val context = LocalContext.current
    val resolver = context.contentResolver
    val images =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) upload("image", { mediaInput(resolver, uri, "图片.png") }, {})
        }
    val files =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) upload("file", { mediaInput(resolver, uri, "文件.txt") }, {})
        }
    val import =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                model.importSticker(account = account) { mediaInput(resolver, uri, "表情.png") }
        }
    var capturePath by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val file = capturePath?.let(::File)
        capturePath = null
        if (file != null) {
            if (success) upload("image", { MediaInput("照片.jpg", file.length(), file::inputStream) }) { file.delete() }
            else file.delete()
        }
    }
    fun takePhoto() {
        val folder = File(context.cacheDir, "captures").apply { mkdirs() }
        try {
            val file = File.createTempFile("camera-", ".jpg", folder)
            capturePath = file.path
            val address = FileProvider.getUriForFile(context, context.packageName + ".attachments", file)
            camera.launch(address)
        } catch (_: ActivityNotFoundException) {
            capturePath?.let { File(it).delete() }
            capturePath = null
            model.showError("没有可用的相机")
        } catch (_: IOException) {
            model.showError("无法保存拍摄的照片")
        }
    }
    if (panel == null) return
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)) {
        HorizontalDivider(thickness = 0.5.dp)
        when (panel) {
            ComposerPanel.Attachments -> {
                val actions = listOf(
                    AttachmentAction("相册", Icons.Outlined.Image) {
                        close()
                        images.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    AttachmentAction("拍照", Icons.Outlined.PhotoCamera) {
                        close()
                        takePhoto()
                    },
                    AttachmentAction("文件", Icons.AutoMirrored.Outlined.InsertDriveFile) {
                        close()
                        files.launch(arrayOf("*/*"))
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
                add = { import.launch(arrayOf("image/*")) },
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
                            .clickable(enabled = !busy, role = Role.Button, onClick = add),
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
