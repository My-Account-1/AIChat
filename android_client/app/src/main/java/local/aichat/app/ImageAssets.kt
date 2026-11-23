package local.aichat.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import local.aichat.ui.ImageAssets

@Composable
internal fun AppViewModel.imageAssets(): ImageAssets {
    val images = remember(this) {
        state.map { ImageAssets(it.identityKey, it.connected, ::assetFile) }.distinctUntilChanged()
    }
    val current by images.collectAsState(ImageAssets(state.value.identityKey, state.value.connected, ::assetFile))
    return current
}
