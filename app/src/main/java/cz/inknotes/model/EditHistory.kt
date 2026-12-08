package cz.inknotes.model

/**
 * Ordered list of items (strokes) with undo/redo of add/remove/replace edits.
 *
 * Items are compared by identity, so two equal-looking strokes are still distinct.
 * Removed and replaced items keep their positions, so z-order survives undo and redo.
 */
class EditHistory<T : Any>(private val maxUndo: Int = 500) {

    /**
     * Removes [removed] (indices in the list before the edit), then inserts [added]
     * (indices in the list after the edit). Both are sorted by index.
     */
    private class Edit<T>(val removed: List<IndexedValue<T>>, val added: List<IndexedValue<T>>)

    private val _items = ArrayList<T>()
    val items: List<T> get() = _items

    private val undoStack = ArrayDeque<Edit<T>>()
    private val redoStack = ArrayDeque<Edit<T>>()

    /** Called after every change of [items], [canUndo] or [canRedo]. */
    var listener: (() -> Unit)? = null

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    /** Appends items on top. */
    fun add(items: Collection<T>) {
        if (items.isEmpty()) return
        val start = _items.size
        record(Edit(emptyList(), items.mapIndexed { i, item -> IndexedValue(start + i, item) }))
    }

    fun remove(items: Collection<T>) {
        val removed = indexed(items)
        if (removed.isEmpty()) return
        record(Edit(removed, emptyList()))
    }

    /** Replaces each key of [replacements] by its value at the same position (move, recolor). */
    fun replace(replacements: Map<T, T>) {
        val removed = indexed(replacements.keys)
        if (removed.isEmpty()) return
        val added = removed.map { IndexedValue(it.index, replacements.getValue(it.value)) }
        record(Edit(removed, added))
    }

    /** Removes [removed] and appends [added] on top, in one undoable step (e.g. a reshaped plot). */
    fun change(removed: Collection<T>, added: Collection<T>) {
        val gone = indexed(removed)
        if (gone.isEmpty() && added.isEmpty()) return
        val start = _items.size - gone.size
        record(Edit(gone, added.mapIndexed { i, item -> IndexedValue(start + i, item) }))
    }

    fun clear() = remove(_items.toList())

    fun undo(): Boolean {
        val edit = undoStack.removeLastOrNull() ?: return false
        apply(remove = edit.added, insert = edit.removed)
        redoStack.addLast(edit)
        listener?.invoke()
        return true
    }

    fun redo(): Boolean {
        val edit = redoStack.removeLastOrNull() ?: return false
        apply(remove = edit.removed, insert = edit.added)
        undoStack.addLast(edit)
        listener?.invoke()
        return true
    }

    /** Replaces the whole content without undo history (e.g. after loading a file). */
    fun reset(items: Collection<T>) {
        _items.clear()
        _items.addAll(items)
        undoStack.clear()
        redoStack.clear()
        listener?.invoke()
    }

    private fun record(edit: Edit<T>) {
        apply(remove = edit.removed, insert = edit.added)
        undoStack.addLast(edit)
        while (undoStack.size > maxUndo) undoStack.removeFirst()
        redoStack.clear()
        listener?.invoke()
    }

    /** Removes by identity (descending, so indices stay valid), then inserts ascending. */
    private fun apply(remove: List<IndexedValue<T>>, insert: List<IndexedValue<T>>) {
        for (r in remove.asReversed()) {
            val i = if (_items.getOrNull(r.index) === r.value) r.index else indexOfIdentity(r.value)
            if (i >= 0) _items.removeAt(i)
        }
        for ((index, item) in insert) _items.add(index.coerceIn(0, _items.size), item)
    }

    private fun indexed(items: Collection<T>): List<IndexedValue<T>> =
        items.mapNotNull { item -> indexOfIdentity(item).takeIf { it >= 0 }?.let { IndexedValue(it, item) } }
            .distinctBy { it.index }
            .sortedBy { it.index }

    private fun indexOfIdentity(item: T): Int = _items.indexOfFirst { it === item }
}
