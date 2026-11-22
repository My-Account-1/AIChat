package local.aichat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import local.aichat.app.AppViewModel
import local.aichat.data.ApiException
import local.aichat.data.MediaAsset

@Composable
internal fun AssetImage(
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
internal fun ImagePreview(
    asset: MediaAsset,
    model: AppViewModel,
    gallery: List<MediaAsset> = listOf(asset),
    dismiss: () -> Unit,
) {
    PhotoPreview(
        count = gallery.size, initial = gallery.indexOf(asset), dismiss = dismiss,
    ) { index, modifier ->
        AssetImage(gallery[index], model, modifier, bound = 1800)
    }
}

@Composable
internal fun PhotoPreview(
    count: Int,
    initial: Int,
    dismiss: () -> Unit,
    photo: @Composable (Int, Modifier) -> Unit,
) {
    val pager = rememberPagerState(initialPage = initial, pageCount = { count })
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
                    if (count > 1) Text("${pager.currentPage + 1} / $count", color = Color.White)
                }
                Spacer(Modifier.width(48.dp))
            }
            HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth()) { index ->
                photo(index, Modifier.fillMaxSize())
            }
        }
    }
}
