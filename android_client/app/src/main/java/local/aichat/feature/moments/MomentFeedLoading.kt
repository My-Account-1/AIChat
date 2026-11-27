package local.aichat.feature.moments

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import local.aichat.app.AppViewModel
import local.aichat.data.AccountScope
import local.aichat.data.MomentFeed
import local.aichat.data.ProjectionChanged

/** 分页失败可重新请求，单帖补读依序执行以免角色变动时同时发出大量请求。 */
internal class MomentFeedLoading(
    private val loadPage: suspend (Long?) -> Unit,
) {
    var pageLoading by mutableStateOf(false)
        private set
    var pageFailed by mutableStateOf(false)
        private set
    var refreshFailed by mutableStateOf(false)
    var refreshRetry by mutableIntStateOf(0)
    var nextPage: (Long?) -> Unit = {}

    suspend fun load(before: Long?) {
        if (pageLoading) return
        pageLoading = true
        pageFailed = false
        try {
            loadPage(before)
        } catch (_: ProjectionChanged) {
            // 新快照的页面会重新发起读取。
        } catch (_: IOException) {
            pageFailed = true
        } catch (_: SQLiteException) {
            pageFailed = true
        } finally {
            pageLoading = false
        }
    }
}

@Composable
internal fun rememberMomentFeedLoading(
    account: AccountScope,
    snapshot: Long,
    feed: MomentFeed,
    connected: Boolean,
    model: AppViewModel,
): MomentFeedLoading {
    val loading = remember(account, snapshot) {
        MomentFeedLoading { before -> model.loadMomentPage(account, snapshot, before) }
    }
    val scope = rememberCoroutineScope()
    val currentFeed by rememberUpdatedState(feed)
    val currentConnection by rememberUpdatedState(connected)
    loading.nextPage = { before ->
        if (currentConnection && (if (before == null) !currentFeed.loaded else currentFeed.nextBefore == before)) {
            scope.launch { loading.load(before) }
        }
    }
    LaunchedEffect(loading, connected) {
        if (connected && !currentFeed.loaded) loading.load(before = null)
    }
    LaunchedEffect(loading, connected, loading.refreshRetry) {
        if (!connected) return@LaunchedEffect
        loading.refreshFailed = false
        try {
            snapshotFlow { currentFeed.refresh.minByOrNull { it.value }?.toPair() }
                .filterNotNull()
                .collect { (id, mark) -> model.refreshMomentPost(account, snapshot, id, mark) }
        } catch (_: ProjectionChanged) {
            // 新快照清除了旧帖和补读标记。
        } catch (_: IOException) {
            loading.refreshFailed = true
        } catch (_: SQLiteException) {
            loading.refreshFailed = true
        }
    }
    return loading
}

@Composable
internal fun MomentFeedFooter(feed: MomentFeed, connected: Boolean, loading: MomentFeedLoading) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val refreshingPosts = connected && feed.refresh.isNotEmpty() && !loading.refreshFailed
        if (loading.pageLoading || connected && !feed.loaded && !loading.pageFailed || refreshingPosts) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
        } else if (loading.pageFailed && connected) {
            TextButton(onClick = { loading.nextPage(feed.nextBefore) }) { Text("重新加载动态") }
        } else if (!feed.loaded) {
            Text("连接后查看动态", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (feed.nextBefore != null && connected) {
            TextButton(onClick = { loading.nextPage(feed.nextBefore) }) { Text("更早动态") }
        } else if (feed.posts.isEmpty() && feed.refresh.isEmpty()) {
            Text("暂无动态", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (connected && feed.refresh.isNotEmpty() && loading.refreshFailed) {
            TextButton(onClick = { loading.refreshRetry++ }) { Text("重试更新动态") }
        }
    }
}
