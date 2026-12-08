package cz.inknotes.live

import kotlinx.serialization.Serializable
import java.util.IdentityHashMap

/** A stroke as the PC viewer draws it: filled outline polygons in document coordinates. */
@Serializable
data class LiveStroke(val id: Int, val color: String, val alpha: Float, val polys: List<List<Float>>)

/** Shape of a stroke without its id, produced by the converter. */
data class StrokeShape(val color: String, val alpha: Float, val polys: List<List<Float>>)

/**
 * What the tablet currently shows, shared with the PC live viewer: the open document's layout
 * and its strokes, with a version log so the viewer only fetches what changed. Updated from the UI
 * thread, read by server threads (long polling). Pure Kotlin; strokes are of any type [T] and are
 * converted to outlines lazily, once per stroke.
 */
class LiveShare<T : Any>(
    private val convert: (T) -> StrokeShape,
    /** Seed for document ids, so ids from before an app restart are never reused. */
    firstDocId: Int = 0,
) {

    @Serializable
    data class Page(val width: Float, val height: Float, val top: Float)

    @Serializable
    data class Doc(
        val id: Int,
        val title: String,
        /** "notebook" (PDF pages) or "sketch". */
        val kind: String,
        val pageWidth: Float,
        val pages: List<Page>,
    )

    @Serializable
    data class Viewport(val docId: Int, val x: Float, val y: Float, val width: Float, val height: Float)

    @Serializable
    data class Changes(
        val docId: Int,
        val version: Long,
        /** True when [added] is the complete stroke list (first request or log too old). */
        val reset: Boolean,
        val added: List<LiveStroke>,
        val removed: List<Int>,
    )

    private class Event(val version: Long, val id: Int, val added: Boolean)

    private val lock = Object()
    private var doc: Doc? = null
    private var docCounter = firstDocId
    private var version = 0L
    private var nextId = 1
    private val ids = IdentityHashMap<T, Int>()
    private val byId = LinkedHashMap<Int, T>()
    private val shapes = HashMap<Int, StrokeShape>()
    private val log = ArrayDeque<Event>()
    private var viewport: Viewport? = null
    /** Bumped whenever [viewport] changes (also on open and close), for [viewport]'s long poll. */
    private var viewportSeq = 0L

    val currentDoc: Doc? get() = synchronized(lock) { doc }

    /** Starts sharing a newly opened document (replaces the previous one). */
    fun open(title: String, kind: String, pageWidth: Float, pages: List<Page>): Doc = synchronized(lock) {
        ids.clear(); byId.clear(); shapes.clear(); log.clear()
        viewport = null
        viewportSeq++
        version++
        Doc(++docCounter, title, kind, pageWidth, pages).also {
            doc = it
            lock.notifyAll()
        }
    }

    /** Stops sharing (the document was closed). */
    fun close() = synchronized(lock) {
        doc = null
        ids.clear(); byId.clear(); shapes.clear(); log.clear()
        version++
        viewportSeq++
        lock.notifyAll()
    }

    /** The full current stroke list, in z-order; only differences are recorded. */
    fun update(strokes: List<T>) = synchronized(lock) {
        if (doc == null) return
        val current = java.util.Collections.newSetFromMap(IdentityHashMap<T, Boolean>()).apply { addAll(strokes) }
        val gone = ids.entries.filter { it.key !in current }.map { it.key to it.value }
        val new = strokes.filter { it !in ids }
        if (gone.isEmpty() && new.isEmpty()) return
        // One update = one version, so the viewer applies it atomically.
        version++
        for ((s, id) in gone) {
            ids.remove(s); byId.remove(id); shapes.remove(id)
            log.addLast(Event(version, id, added = false))
        }
        for (s in new) {
            val id = nextId++
            ids[s] = id; byId[id] = s
            log.addLast(Event(version, id, added = true))
        }
        while (log.size > MAX_LOG) log.removeFirst()
        lock.notifyAll()
    }

    fun setViewport(x: Float, y: Float, width: Float, height: Float) = synchronized(lock) {
        val d = doc ?: return
        val v = Viewport(d.id, x, y, width, height)
        if (v == viewport) return
        viewport = v
        viewportSeq++
        lock.notifyAll()
    }

    fun viewport(): Viewport? = synchronized(lock) { viewport }

    /**
     * The viewport once it differs from the one the viewer saw as [since], waiting up to
     * [waitMs]: (its sequence number, the viewport or null without a document).
     */
    fun viewport(since: Long, waitMs: Long): Pair<Long, Viewport?> = synchronized(lock) {
        val deadline = System.currentTimeMillis() + waitMs
        while (viewportSeq <= since) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        viewportSeq to viewport
    }

    /** The open document, waiting up to [waitMs] for one to be opened. */
    fun awaitDoc(waitMs: Long): Doc? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + waitMs
        while (doc == null) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        doc
    }

    /**
     * Changes after [since] for document [docId], waiting up to [waitMs] for something new.
     * Returns null when [docId] is no longer the open document (the viewer should reload).
     */
    fun changes(docId: Int, since: Long, waitMs: Long): Changes? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + waitMs
        while (doc?.id == docId && version <= since) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        val d = doc ?: return null
        if (d.id != docId) return null
        val oldest = log.firstOrNull()?.version
        val reset = since <= 0 || (oldest != null && since < oldest - 1)
        if (reset) return Changes(d.id, version, true, byId.keys.map(::live), emptyList())
        val added = LinkedHashSet<Int>()
        val removed = LinkedHashSet<Int>()
        for (e in log) {
            if (e.version <= since) continue
            if (e.added) added += e.id else if (!added.remove(e.id)) removed += e.id
        }
        Changes(d.id, version, false, added.filter { it in byId }.map(::live), removed.toList())
    }

    private fun live(id: Int): LiveStroke {
        val shape = shapes.getOrPut(id) { convert(byId.getValue(id)) }
        return LiveStroke(id, shape.color, shape.alpha, shape.polys)
    }

    private companion object {
        const val MAX_LOG = 20_000
    }
}
