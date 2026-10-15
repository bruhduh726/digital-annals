package cz.inknotes.ui

import android.util.Log
import androidx.ink.strokes.Stroke
import com.tom_roush.pdfbox.pdmodel.PDDocument
import cz.inknotes.canvas.InkConvert
import cz.inknotes.model.InkBrush
import cz.inknotes.pdf.NotebookIndex
import cz.inknotes.pdf.NotebookPages
import cz.inknotes.pdf.PageLayout
import cz.inknotes.pdf.PdfInk
import cz.inknotes.pdf.PdfAppend
import cz.inknotes.pdf.PdfSave
import cz.inknotes.pdf.PdfStructure
import com.tom_roush.pdfbox.io.RandomAccessBuffer
import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream
import com.tom_roush.pdfbox.io.RandomAccessRead
import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.FileVersion
import cz.inknotes.vault.Recovery
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.sync.Mutex
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * One PDF (handwritten notebook or any PDF) being written on. Strokes live in document
 * coordinates of the stacked [PageLayout]; on save each stroke goes to the page where it starts.
 * A save rewrites only pages whose strokes changed, converts only new strokes ([NotebookIndex]),
 * and streams an incremental update to a temp file that atomically replaces the PDF, never over
 * changes that arrived via sync. Call from a background thread under [lock].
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
    private val index = NotebookIndex<Stroke>()
    /** For appending saves; null when they are not possible (PdfBox saves instead). */
    private var structure: PdfStructure? = null

    class Opened(val layout: PageLayout, val strokes: List<Stroke>, val rotatedPages: Int)

    fun open(): Opened {
        val t0 = System.nanoTime()
        val stampBefore = fs.stat(path)
        val sha = fs.sha256(path)
        load { doc, length, _ ->
            val sizes = (0 until doc.numberOfPages).map { doc.getPage(it).cropBox.let { b -> b.width to b.height } }
            val l = PageLayout(sizes)
            // PdfBox is single-threaded: read the stored data in order, then decode and build the
            // stroke meshes (the slow part) on all cores.
            val stored = l.slots.map { slot -> PdfInk.readStored(doc, slot.index) }
            val t1 = System.nanoTime()
            val pages = decodeParallel(l, stored)
            val rotated = (0 until doc.numberOfPages).count { doc.getPage(it).rotation % 360 != 0 }
            layout = l
            index.reset(pages)
            structure = PdfStructure.scan(doc, length)
            version = stampBefore?.let { FileVersion(it, sha) }
            val strokes = pages.values.flatMap { list -> list.map { it.first } }
            Log.i(TAG, "perf: open ${strokes.size} strokes: parse ${(t1 - t0) / 1_000_000} ms, decode ${(System.nanoTime() - t1) / 1_000_000} ms")
            return Opened(l, strokes, rotated)
        }
    }

    /** Decodes stored strokes into canvas strokes, keeping page and z-order. */
    private fun decodeParallel(l: PageLayout, stored: List<List<PdfInk.Stored>>): Map<Int, List<Pair<Stroke, String?>>> {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val tasks = stored.mapIndexed { page, list ->
                val top = l.slots[page].top
                // Chunks of a page, so a page full of strokes still spreads over the cores.
                list.chunked(CHUNK).map { chunk ->
                    pool.submit(Callable {
                        chunk.mapNotNull { st -> PdfInk.decode(st.json)?.let { InkConvert.fromModel(l.shift(it, top)) to st.name } }
                    })
                }
            }
            return tasks.withIndex().associate { (page, futures) -> page to futures.flatMap { it.get() } }
        } finally {
            pool.shutdown()
        }
    }

    fun changedExternally(): Boolean = store.changedSince(path, version)

    /**
     * Writes [strokes]; returns null when the file already contained exactly these strokes.
     * Normally the update is appended directly ([PdfAppend], no parsing); PdfBox does it when the
     * file's structure needs it (first save of an older page, conflict copies, unusual PDFs).
     */
    fun save(strokes: List<Stroke>): DocumentStore.SaveResult? {
        val plans = index.plan(strokes, ::pageOf, ::convert, allPages = false)
        if (plans.isEmpty()) return null
        var used = plans
        var written: List<List<String>> = emptyList()
        var after: PdfStructure? = null
        val st = structure
        val t0 = System.nanoTime()
        var fast = false
        val result = store.save(path, version) { out, conflict ->
            val file = fs.localFile(path)
            if (!conflict && st != null && file != null && file.length() == st.length && plans.all { st.canAppendTo(it.page) }) {
                fast = true
                file.inputStream().use { input -> copyExactly(input, out, st.length) }
                val appended = PdfAppend.append(st, plans.map { PdfAppend.PageUpdate(it.page, it.items) }, out)
                written = appended.names
                after = st.after(appended)
            } else {
                load { doc, length, source ->
                    // A conflict copy must hold the whole document, not just the changed pages.
                    used = if (conflict) index.plan(strokes, ::pageOf, ::convert, allPages = true) else plans
                    val maxPage = used.maxOfOrNull { it.page } ?: -1
                    while (doc.numberOfPages <= maxPage) NotebookPages.insertAfter(doc, doc.numberOfPages - 1)
                    written = used.map { PdfInk.write(doc, it.page, it.items).names }
                    val saved = source().useRead { PdfSave.incremental(doc, it, length, out) }
                    after = PdfStructure.afterSave(doc, saved)
                }
            }
        }
        Log.i(TAG, "perf: save ${if (fast) "appended" else "via PdfBox"} ${plans.sumOf { it.items.size }} strokes on ${plans.size} pages in ${(System.nanoTime() - t0) / 1_000_000} ms")
        // Only after the file was replaced: the index and structure now describe the new file.
        path = result.path
        version = result.version
        structure = after
        index.commit(used, written, strokes)
        return result
    }

    /** Saves [strokes], then inserts a page after [index]. Reopen afterwards. */
    fun insertPageAfter(index: Int, strokes: List<Stroke>): DocumentStore.SaveResult {
        save(strokes)
        return pageOperation { NotebookPages.insertAfter(it, index) }
    }

    /** Deletes page [index] with its strokes (other pages are saved first). Reopen afterwards. */
    fun deletePage(index: Int, strokes: List<Stroke>): DocumentStore.SaveResult {
        save(strokes.filter { pageOf(it) != index })
        return pageOperation { NotebookPages.delete(it, index) }
    }

    /** Changes the page structure with PdfBox (the caller reopens the file afterwards). */
    private fun pageOperation(edit: (PDDocument) -> Unit): DocumentStore.SaveResult {
        val result = store.save(path, version) { out, _ ->
            load { doc, length, source ->
                edit(doc)
                source().useRead { PdfSave.incremental(doc, it, length, out) }
            }
        }
        path = result.path
        version = result.version
        structure = null // reopened by the caller
        return result
    }

    /**
     * Opens the PDF from disk (PdfBox reads it on demand instead of holding all bytes); [block]
     * also gets the length of what was loaded, where an incremental update starts, and a way to
     * read the same bytes again (PdfBox's writer copies them).
     */
    private inline fun <T> load(block: (PDDocument, Long, () -> RandomAccessRead) -> T): T {
        val file = fs.localFile(path)
        if (file != null) {
            val length = file.length()
            return PDDocument.load(file).use { block(it, length) { RandomAccessBufferedFileInputStream(file) } }
        }
        val bytes = fs.readBytes(path)
        return PDDocument.load(bytes).use { block(it, bytes.size.toLong()) { RandomAccessBuffer(bytes) } }
    }

    private inline fun <T> RandomAccessRead.useRead(block: (RandomAccessRead) -> T): T = try { block(this) } finally { close() }

    /** Copies exactly [count] bytes (the file as recorded at open or last save). */
    private fun copyExactly(input: java.io.InputStream, out: OutputStream, count: Long) {
        val buf = ByteArray(64 * 1024)
        var left = count
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw java.io.IOException("file ended early: $left bytes missing")
            out.write(buf, 0, n)
            left -= n
        }
    }

    /** The strokes not saved yet, as page-local file strokes, for a rescue copy. */
    fun rescue(strokes: List<Stroke>): List<Recovery.PageStroke> =
        index.unsaved(strokes).map { s -> pageOf(s).let { page -> Recovery.PageStroke(page, convert(s, page).stroke) } }

    /** Canvas strokes for the rescued strokes that [current] does not contain yet. */
    fun restorable(copy: Recovery.Copy, current: List<Stroke>): List<Stroke> =
        Recovery.missing(copy.strokes, current.map(::recoveryKey)).map { s ->
            // Pages deleted since then: put the strokes on the last page rather than lose them.
            val slot = layout.slots[s.page.coerceIn(0, layout.slots.lastIndex)]
            InkConvert.fromModel(layout.shift(s.stroke, slot.top))
        }

    /** [Recovery.key] computed from the canvas stroke without converting it. */
    private fun recoveryKey(s: Stroke): String {
        val page = pageOf(s)
        val top = layout.slots[page].top
        val inputs = s.inputs
        val n = inputs.size
        val color = InkBrush.colorString(s.brush.colorIntArgb)
        if (n == 0) return Recovery.key(page, color, 0, 0f, 0f, 0f, 0f)
        // The same rounding as InkConvert.toModel, then page units.
        fun r(v: Float) = (v * 100f).roundToInt() / 100f
        val first = inputs.get(0)
        val last = inputs.get(n - 1)
        return Recovery.key(page, color, n, r(first.x), r(first.y) - top, r(last.x), r(last.y) - top)
    }

    private fun pageOf(s: Stroke): Int = layout.pageAt(if (s.inputs.size > 0) s.inputs.get(0).y else 0f)

    /** The stroke in page units, with its outline (only for strokes that are not in the file yet). */
    private fun convert(s: Stroke, page: Int): PdfInk.PageStroke {
        val dy = -layout.slots[page].top
        return PdfInk.PageStroke(layout.shift(InkConvert.toModel(s), dy), InkConvert.outlines(s).map { layout.shift(it, dy) })
    }

    private companion object {
        const val TAG = "InkNotes"
        const val CHUNK = 64
    }
}
