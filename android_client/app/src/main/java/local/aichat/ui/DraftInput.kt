package local.aichat.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.channels.Channel
import local.aichat.data.DraftEdit
import local.aichat.data.fitsTextLimit

internal data class DraftInput(val changes: List<DraftEdit>, val opensMention: Boolean)

/** 保存输入法的区间，然后按原顺序交给聊天或评论草稿。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberDraftInput(limit: Int, onEdit: (DraftInput) -> Unit): InputTransformation {
    val callback = rememberUpdatedState(onEdit)
    val edits = remember { Channel<DraftInput>(Channel.UNLIMITED) }
    LaunchedEffect(edits) {
        for (edit in edits) callback.value(edit)
    }
    return remember(limit, edits) {
        InputTransformation {
            val result = toString()
            if (!result.fitsTextLimit(limit)) {
                revertAllChanges()
            } else if (changes.changeCount > 0) {
                val transformed = List(changes.changeCount) { index ->
                    val old = changes.getOriginalRange(index)
                    val replacement = changes.getRange(index)
                    DraftEdit(old.min, old.max, result.substring(replacement.min, replacement.max))
                }
                edits.trySend(DraftInput(transformed, selection.collapsed && transformed.singleOrNull()?.inserted == "@"))
            }
        }
    }
}

internal fun TextFieldState.showDraft(value: String, cursor: Int = value.length) = edit {
    replace(0, length, value)
    selection = TextRange(cursor)
}
