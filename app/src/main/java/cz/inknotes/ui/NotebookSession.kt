package cz.inknotes.ui

import androidx.ink.strokes.Stroke
import com.tom_roush.pdfbox.pdmodel.PDDocument
import cz.inknotes.canvas.InkConvert
import cz.inknotes.pdf.NotebookPages
import cz.inknotes.pdf.PageLayout
import cz.inknotes.pdf.PdfInk
import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.FileVersion
import cz.inknotes.vault.Recovery
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.sync.Mutex
import java.io.ByteArrayOutputStream
import java.util.IdentityHashMap

/**
 * One PDF (handwritten notebook or any PDF) being written on. Strokes live in document
 * coordinates of the stacked [PageLayout]; on save each stroke goes to the page where it starts.
 * Saves reopen the file, rewrite only pages whose strokes changed and append an incremental
 * update, written atomically and never over changes that arrived via sync.
 * Call from a background thread under [lock].
 */
class NotebookSession(private val fs: VaultFs, path: String) {
    var path: String = path
        private set
    var version: FileVersion? = null
        private set
    var layout = PageLayout(emptyList())
        private set

    @Volatile
    var dirty = false
    val lock = Mutex()

    private val store = DocumentStore(fs)

    /** Converted strokes (page units) by stroke identity; strokes are immutable, layout fixed. */
    private val converted = IdentityHashMap<Stroke, Pair<Int, PdfInk.PageStroke>>()

    class Opened(val layout: PageLayout, val strokes: List<Stroke>, val rotatedPages: Int)

    fun open(): Opened {
        val stampBefore = fs.stat(path)
        val bytes = fs.readBytes(path)
        PDDocument.load(bytes).use { doc ->
            val sizes = (0 until doc.numberOfPages).map { doc.getPage(it).cropBox.let { b -> b.width to b.height } }
            val l = PageLayout(sizes)
            val strokes = ArrayList<Stroke>()
            converted.clear()
            for (slot in l.slots) {
                for (model in PdfInk.read(doc, slot.index)) {
                    strokes += InkConvert.fromModel(l.shift(model, slot.top))
                }
            }
            val rotated = (0 until doc.numberOfPages).count { doc.getPage(it).rotation % 360 != 0 }
            layout = l
            version = stampBefore?.let { FileVersion.of(it, bytes) }
            return Opened(l, strokes, rotated)
        }
    }

    fun changedExternally(): Boolean = store.changedSince(path, version)

    /** Writes [strokes]; returns null when the file already contained exactly these strokes. */
    fun save(strokes: List<Stroke>): DocumentStore.SaveResult? {
        val byPage = assign(strokes)
        val bytes = PDDocument.load(fs.readBytes(path)).use { doc ->
            var changed = false
            for (slot in layout.slots) {
                if (slot.index >= doc.numberOfPages) break
                changed = PdfInk.write(doc, slot.index, byPage[slot.index].orEmpty()) or changed
            }
            if (!changed) return null
            ByteArrayOutputStream().also { doc.saveIncremental(it) }.toByteArray()
        }
        return commit(bytes)
    }

    /** Saves [strokes], then inserts a page after [index]. Reopen afterwards. */
    fun insertPageAfter(index: Int, strokes: List<Stroke>): DocumentStore.SaveResult {
        save(strokes)
        return pageOperation { NotebookPages.insertAfter(it, index) }
    }

    /** Deletes page [index] with its strokes (other pages are saved first). Reopen afterwards. */
    fun deletePage(index: Int, strokes: List<Stroke>): DocumentStore.SaveResult {
        val slot = layout.slots[index]
        save(strokes.filter { layout.pageAt(firstY(it)) != slot.index })
        return pageOperation { NotebookPages.delete(it, index) }
    }

    private fun pageOperation(edit: (PDDocument) -> Unit): DocumentStore.SaveResult {
        val bytes = PDDocument.load(fs.readBytes(path)).use { doc ->
            edit(doc)
            ByteArrayOutputStream().also { doc.saveIncremental(it) }.toByteArray()
        }
        return commit(bytes)
    }

    private fun commit(bytes: ByteArray): DocumentStore.SaveResult {
        val result = store.save(path, version, bytes)
        path = result.path
        version = result.version
        return result
    }

    /** The strokes as page-local file strokes, for a rescue copy. */
    fun rescue(strokes: List<Stroke>): List<Recovery.PageStroke> =
        assign(strokes).flatMap { (page, list) -> list.map { Recovery.PageStroke(page, it.stroke) } }

    /** Canvas strokes for the rescued strokes that [current] does not contain yet. */
    fun restorable(copy: Recovery.Copy, current: List<Stroke>): List<Stroke> =
        Recovery.missing(copy.strokes, rescue(current)).map { s ->
            // Pages deleted since then: put the strokes on the last page rather than lose them.
            val slot = layout.slots[s.page.coerceIn(0, layout.slots.lastIndex)]
            InkConvert.fromModel(layout.shift(s.stroke, slot.top))
        }

    /** Groups strokes by the page their first point lies on, converted to that page's units. */
    private fun assign(strokes: List<Stroke>): Map<Int, List<PdfInk.PageStroke>> {
        val live = java.util.Collections.newSetFromMap(IdentityHashMap<Stroke, Boolean>()).apply { addAll(strokes) }
        converted.keys.retainAll(live)
        val result = LinkedHashMap<Int, MutableList<PdfInk.PageStroke>>()
        for (s in strokes) {
            val (page, ps) = converted.getOrPut(s) {
                val page = layout.pageAt(firstY(s))
                val dy = -layout.slots[page].top
                page to PdfInk.PageStroke(layout.shift(InkConvert.toModel(s), dy), InkConvert.outlines(s).map { layout.shift(it, dy) })
            }
            result.getOrPut(page) { ArrayList() } += ps
        }
        return result
    }

    private fun firstY(s: Stroke): Float = if (s.inputs.size > 0) s.inputs.get(0).y else 0f
}
