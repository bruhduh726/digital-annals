package cz.inknotes.markdown

/**
 * Undo/redo for the text editor. Consecutive small edits within [coalesceMs] form one undo step,
 * so undo removes a typed word or burst rather than single characters.
 */
class TextHistory(private val maxSteps: Int = 300, private val coalesceMs: Long = 1000) {

    data class Snapshot(val text: String, val selectionStart: Int, val selectionEnd: Int)

    private val undo = ArrayDeque<Snapshot>()
    private val redo = ArrayDeque<Snapshot>()
    private var lastRecord = Long.MIN_VALUE / 2

    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    /** Call before applying an edit; [before] is the state the edit replaces. */
    fun record(before: Snapshot, after: String, now: Long) {
        if (before.text == after) return
        val bigEdit = kotlin.math.abs(after.length - before.text.length) > 1
        if (bigEdit || now - lastRecord > coalesceMs || undo.isEmpty()) {
            undo.addLast(before)
            while (undo.size > maxSteps) undo.removeFirst()
        }
        // A big edit (paste, insert sketch) is always its own step; don't extend it.
        lastRecord = if (bigEdit) Long.MIN_VALUE / 2 else now
        redo.clear()
    }

    fun undo(current: Snapshot): Snapshot? {
        val prev = undo.removeLastOrNull() ?: return null
        redo.addLast(current)
        lastRecord = Long.MIN_VALUE / 2
        return prev
    }

    fun redo(current: Snapshot): Snapshot? {
        val next = redo.removeLastOrNull() ?: return null
        undo.addLast(current)
        lastRecord = Long.MIN_VALUE / 2
        return next
    }

    fun clear() {
        undo.clear(); redo.clear()
    }
}
