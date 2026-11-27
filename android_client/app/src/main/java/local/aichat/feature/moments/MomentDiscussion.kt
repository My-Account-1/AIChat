package local.aichat.feature.moments

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import local.aichat.data.MomentComment
import local.aichat.data.MomentPerson
import local.aichat.data.ProjectionChanged
import org.json.JSONException

/** 同一列表只发出一个分页请求，断开后仍可看已读内容。 */
@Composable
internal fun <T : Any> MomentPageFooter(
    loaded: Boolean,
    after: T?,
    connected: Boolean,
    moreLabel: String,
    emptyLabel: String?,
    request: suspend (T?) -> Unit,
) {
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun load(cursor: T?) {
        if (busy) return
        busy = true
        failed = false
        try {
            request(cursor)
        } catch (_: ProjectionChanged) {
            // 页面会随新快照重新读取。
        } catch (_: IOException) {
            failed = true
        } catch (_: SQLiteException) {
            failed = true
        } catch (_: JSONException) {
            failed = true
        } finally {
            busy = false
        }
    }

    LaunchedEffect(loaded, connected) {
        if (!loaded && connected) load(null)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        when {
            busy || connected && !loaded && !failed -> LinearProgressIndicator(Modifier.fillMaxWidth())
            failed && connected -> TextButton(onClick = { scope.launch { load(after) } }) { Text("重新加载") }
            !loaded && !connected -> Text("连接后加载")
            after != null && connected -> TextButton(onClick = { scope.launch { load(after) } }) { Text(moreLabel) }
            loaded && emptyLabel != null -> Text(emptyLabel)
        }
    }
}

/** 显示跨页回复时，目标作者来自同一条考量可见性的评论记录。 */
@Composable
internal fun MomentCommentRow(
    comment: MomentComment,
    personName: (MomentPerson) -> String,
    enabled: Boolean,
    reply: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val nameStyle = SpanStyle(color = colors.tertiary, fontWeight = FontWeight.Medium)
    val content = buildAnnotatedString {
        withStyle(nameStyle) { append(personName(comment.author)) }
        comment.replyAuthor?.let { parent ->
            append(" 回复 ")
            withStyle(nameStyle) { append(personName(parent)) }
        }
        append("：")
        append(comment.text)
    }
    Text(
        content,
        modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "回复评论", enabled = enabled, onClick = reply)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        style = MaterialTheme.typography.bodyMedium,
    )
    HorizontalDivider()
}

/** 读取出错时只重建当前列表的本地观察。 */
@Composable
internal fun <T> observeMomentContent(origin: Any, observe: () -> Flow<Result<T>>): Pair<Result<T>?, () -> Unit> =
    key(origin) {
        var retry by remember { mutableStateOf(0) }
        key(retry) {
            val source = remember { observe() }
            val content by source.collectAsState(initial = null)
            content to { retry++ }
        }
    }

@Composable
internal fun MomentReadError(retry: () -> Unit) {
    TextButton(onClick = retry, modifier = Modifier.padding(horizontal = 16.dp)) {
        Text("读取失败，重试")
    }
}
