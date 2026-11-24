package local.aichat.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import local.aichat.data.AccountScope
import local.aichat.data.SessionChanged
import local.aichat.ui.ImageAssets

/** 媒体操作与页面正文使用同一次渲染的账号状态。 */
internal data class PageMedia(val account: AccountScope?, val connected: Boolean)

internal val LocalPageMedia = compositionLocalOf { PageMedia(account = null, connected = false) }

@Composable
internal fun AppViewModel.imageAssets(): ImageAssets {
    val media = LocalPageMedia.current
    return remember(this, media) {
        ImageAssets(account = media.account, connected = media.connected) { asset ->
            val account = media.account ?: throw SessionChanged("请重新登录")
            assetFile(account = account, asset = asset)
        }
    }
}
