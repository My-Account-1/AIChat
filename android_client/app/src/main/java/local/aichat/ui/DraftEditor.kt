package local.aichat.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import local.aichat.data.ChatDraft
import local.aichat.data.DraftEdit
import local.aichat.data.fitsTextLimit

/** 发送与切页同步读取已应用的编辑，撤销快照同时保存身份和选区。 */
@OptIn(ExperimentalFoundationApi::class)
internal class DraftEditor(initial: ChatDraft, selection: TextRange) {
    private data class Snapshot(val draft: ChatDraft, val selection: TextRange)
    private data class Edit(
        val before: String,
        val beforeSelection: TextRange,
        val selection: TextRange,
        val changes: List<DraftEdit>,
    )

    val field = TextFieldState(initial.text, selection)
    private val pending = ArrayDeque<Edit>()
    private val history = mutableListOf(Snapshot(initial, selection))
    private var position = 0
    var metadataRevision by mutableIntStateOf(0)
        private set
    var maxLength = Int.MAX_VALUE
    val input = InputTransformation {
        val result = toString()
        val before = field.text.toString()
        if (!result.fitsTextLimit(maxLength)) {
            revertAllChanges()
        } else if (changes.changeCount > 0) {
            val ranges = List(changes.changeCount) { index ->
                val original = changes.getOriginalRange(index)
                val inserted = changes.getRange(index)
                DraftEdit(original.min, original.max, result.substring(inserted.min, inserted.max))
            }
            pending.addLast(Edit(before, field.selection, this.selection, ranges))
            if (result == before) metadataRevision++
        }
    }

    fun current(): ChatDraft {
        synchronize()
        return history[position].draft
    }

    fun synchronize(): Boolean {
        var mention = false
        while (pending.isNotEmpty()) {
            val edit = pending.removeFirst()
            resolveText(edit.before, edit.beforeSelection)
            val before = history[position]
            history[position] = before.copy(selection = edit.beforeSelection)
            remember(Snapshot(before.draft.edit(edit.changes), edit.selection))
            mention = edit.selection.collapsed && edit.changes.singleOrNull()?.inserted == "@"
        }
        return if (resolveText(field.text.toString(), field.selection)) false else mention
    }

    fun replace(draft: ChatDraft, cursor: Int = draft.text.length, reset: Boolean = false) {
        synchronize()
        val next = Snapshot(draft, TextRange(cursor))
        if (reset) {
            position = 0
            history.clear()
            history.add(next)
        } else {
            history[position] = history[position].copy(selection = field.selection)
            remember(next)
        }
        show(next)
    }

    fun step(redo: Boolean) {
        synchronize()
        val next = position + if (redo) 1 else -1
        if (next in history.indices) {
            position = next
            show(history[next])
            metadataRevision++
        }
    }

    private fun resolveText(text: String, selection: TextRange): Boolean {
        val draft = history[position].draft
        if (draft.text == text) return false
        val previous = history.indices.filter { history[it].draft.text == text }.minByOrNull {
            kotlin.math.abs(it - position)
        }
        if (previous != null) position = previous
        else remember(Snapshot(draft.reconcileText(text), selection))
        return true
    }

    private fun remember(next: Snapshot) {
        history.subList(position + 1, history.size).clear()
        history.add(next)
        if (history.size > 100) history.removeAt(0)
        position = history.lastIndex
    }

    private fun show(snapshot: Snapshot) {
        field.edit {
            if (toString() != snapshot.draft.text) replace(0, length, snapshot.draft.text)
            selection = snapshot.selection
        }
    }
}

internal fun Modifier.draftUndo(editor: DraftEditor) = onPreviewKeyEvent {
    if (it.type != KeyEventType.KeyDown || !it.isCtrlPressed) return@onPreviewKeyEvent false
    when (it.key) {
        Key.Z -> editor.step(redo = it.isShiftPressed)
        Key.Y -> editor.step(redo = true)
        else -> return@onPreviewKeyEvent false
    }
    true
}
