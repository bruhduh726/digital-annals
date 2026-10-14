package cz.inknotes.ui

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import cz.inknotes.markdown.EmbedFormatter
import cz.inknotes.markdown.MdInserter
import cz.inknotes.markdown.NoteFile
import cz.inknotes.markdown.RelativePath
import cz.inknotes.markdown.TextHistory
import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Editor state of one open note. Lives in [AppRoot] (not in the screen) so it survives a trip to
 * the sketch canvas, e.g. "New sketch here" followed by inserting the embed at the cursor.
 */
class NoteEditorState(fs: VaultFs, path: String) {
    val file = NoteFile(fs, path)
    private val history = TextHistory()
    private val lock = Mutex()

    val path: String get() = file.path

    var value by mutableStateOf(TextFieldValue(""))
        private set
    var loaded by mutableStateOf(false)
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set
    var preview by mutableStateOf(false)

    /** Saved/unsaved indicator; recomputed from text so undoing back to the saved text clears it. */
    var savedText by mutableStateOf("")
        private set
    val dirty: Boolean get() = loaded && value.text != savedText

    /** Preview scroll position (first visible block, offset) to restore after returning from a sketch. */
    var previewScroll = 0 to 0

    suspend fun load() {
        val text = withContext(Dispatchers.IO) { lock.withLock { file.load() } }
        history.clear()
        value = TextFieldValue(text, TextRange(text.length))
        savedText = text
        loaded = true
        updateFlags()
    }

    /** Reloads if the file changed on another device and there are no local edits. */
    suspend fun reloadIfChangedExternally(): Boolean {
        if (!loaded || dirty) return false
        val changed = withContext(Dispatchers.IO) { runCatching { file.changedExternally() }.getOrDefault(false) }
        if (!changed) return false
        val cursor = value.selection.start
        load()
        value = value.copy(selection = TextRange(cursor.coerceAtMost(value.text.length)))
        return true
    }

    fun onValueChange(new: TextFieldValue) {
        if (new.text != value.text) history.record(snapshot(), new.text, SystemClock.uptimeMillis())
        value = new
        updateFlags()
    }

    fun undo() {
        history.undo(snapshot())?.let(::restore)
        updateFlags()
    }

    fun redo() {
        history.redo(snapshot())?.let(::restore)
        updateFlags()
    }

    /** Inserts `![](relative/path.svg)` for [sketchPath] at the cursor (end of the selection). */
    fun insertSketch(sketchPath: String) {
        val embed = EmbedFormatter.markdownImage(RelativePath.relative(path, sketchPath))
        val edit = MdInserter.insertBlock(value.text, value.selection.max, embed)
        onValueChange(TextFieldValue(edit.text, TextRange(edit.cursor)))
    }

    fun select(start: Int, end: Int) {
        value = value.copy(selection = TextRange(start, end))
    }

    /** Saves if there are unsaved edits; null when nothing needed saving. */
    suspend fun save(): DocumentStore.SaveResult? {
        if (!dirty) return null
        val text = value.text
        val result = withContext(Dispatchers.IO) { lock.withLock { file.save(text) } }
        savedText = text
        return result
    }

    private fun snapshot() = TextHistory.Snapshot(value.text, value.selection.start, value.selection.end)

    private fun restore(s: TextHistory.Snapshot) {
        value = TextFieldValue(s.text, TextRange(s.selectionStart, s.selectionEnd))
    }

    private fun updateFlags() {
        canUndo = history.canUndo
        canRedo = history.canRedo
    }
}
