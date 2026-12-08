package cz.inknotes.ui

import android.graphics.BitmapFactory
import android.util.Log
import androidx.ink.strokes.Stroke
import com.tom_roush.pdfbox.pdmodel.PDDocument
import cz.inknotes.canvas.InkConvert
import cz.inknotes.canvas.PlacedImage
import cz.inknotes.canvas.StrokeOps
import cz.inknotes.model.InkBrush
import cz.inknotes.pdf.NotebookFactory
import cz.inknotes.pdf.NotebookIndex
import cz.inknotes.pdf.NotebookPages
import cz.inknotes.pdf.PageLayout
import cz.inknotes.pdf.PdfImage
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
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * One PDF (handwritten notebook or any PDF) being written on. Strokes live in document
 * coordinates of the stacked [PageLayout]; on save each stroke goes to the page where it starts.
 * A save rewrites only pages whose strokes changed, converts only new strokes ([NotebookIndex]),
 * and streams an incremental update to a temp file that atomically replaces the PDF, never over
 * changes that arrived via sync. Placed images ([PlacedImage]) are saved the same way, but a page
 * with image changes always goes through the slower (still correct) PdfBox path: images are few,
 * so no per-image diffing is needed. Call from a background thread under [lock].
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
    /** The images last known to match the file, by page (identity; images are immutable). */
    private var savedImages: Map<Int, List<PlacedImage>> = emptyMap()
    private var rotatedPages = 0

    class Opened(val layout: PageLayout, val strokes: List<Stroke>, val images: List<PlacedImage>, val rotatedPages: Int)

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
            val imagesByPage = l.slots.associate { slot -> slot.index to readImages(doc, slot.index, slot.top) }
            val t1 = System.nanoTime()
            val pages = decodeParallel(l, stored)
            val rotated = (0 until doc.numberOfPages).count { doc.getPage(it).rotation % 360 != 0 }
            layout = l
            rotatedPages = rotated
            index.reset(pages)
            savedImages = imagesByPage
            structure = PdfStructure.scan(doc, length)
            version = stampBefore?.let { FileVersion(it, sha) }
            val strokes = pages.values.flatMap { list -> list.map { it.first } }
            val images = imagesByPage.values.flatten()
            Log.i(TAG, "perf: open ${strokes.size} strokes, ${images.size} images: parse ${(t1 - t0) / 1_000_000} ms, decode ${(System.nanoTime() - t1) / 1_000_000} ms")
            return Opened(l, strokes, images, rotated)
        }
    }

    /** Images stored on [pageIndex], decoded and shifted to the canvas's absolute coordinates. */
    private fun readImages(doc: PDDocument, pageIndex: Int, top: Float): List<PlacedImage> =
        PdfImage.read(doc, pageIndex).mapNotNull { img ->
            val bitmap = runCatching { BitmapFactory.decodeByteArray(img.jpeg, 0, img.jpeg.size) }.getOrNull() ?: return@mapNotNull null
            PlacedImage(bitmap, img.jpeg, img.x, img.y + top, img.width, img.height, img.rotation)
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
     * Writes [strokes] and [images]; returns null when the file already matches both. Normally
     * the update is appended directly ([PdfAppend], no parsing); PdfBox does it when the file's
     * structure needs it (first save of an older page, conflict copies, unusual PDFs) or a page's
     * images changed (always rewritten in full, there being few of them).
     */
    fun save(strokes: List<Stroke>, images: List<PlacedImage> = emptyList()): DocumentStore.SaveResult? {
        val plans = index.plan(strokes, ::pageOf, ::convert, allPages = false)
        val imagesByPage = images.groupBy(::pageOfImage)
        val dirtyImagePages = (imagesByPage.keys + savedImages.keys).filter { !sameImages(imagesByPage[it], savedImages[it]) }.toSet()
        if (plans.isEmpty() && dirtyImagePages.isEmpty()) return null
        var used = plans
        var usedImagePages = dirtyImagePages
        var written: List<List<String>> = emptyList()
        var after: PdfStructure? = null
        val st = structure
        val t0 = System.nanoTime()
        var fast = false
        val result = store.save(path, version) { out, conflict ->
            val file = fs.localFile(path)
            if (!conflict && dirtyImagePages.isEmpty() && st != null && file != null && file.length() == st.length && plans.all { st.canAppendTo(it.page) }) {
                fast = true
                file.inputStream().use { input -> copyExactly(input, out, st.length) }
                val appended = PdfAppend.append(st, plans.map { PdfAppend.PageUpdate(it.page, it.items) }, out)
                written = appended.names
                after = st.after(appended)
            } else {
                load { doc, length, source ->
                    // A conflict copy must hold the whole document, not just the changed pages.
                    used = if (conflict) index.plan(strokes, ::pageOf, ::convert, allPages = true) else plans
                    usedImagePages = if (conflict) (imagesByPage.keys + savedImages.keys) else dirtyImagePages
                    val maxPage = maxOf(used.maxOfOrNull { it.page } ?: -1, usedImagePages.maxOrNull() ?: -1)
                    while (doc.numberOfPages <= maxPage) NotebookPages.insertAfter(doc, doc.numberOfPages - 1)
                    written = used.map { PdfInk.write(doc, it.page, it.items).names }
                    for (page in usedImagePages) {
                        PdfImage.write(doc, page, imagesByPage[page].orEmpty().map { convertImage(it, page) })
                    }
                    val saved = source().useRead { PdfSave.incremental(doc, it, length, out) }
                    after = PdfStructure.afterSave(doc, saved)
                }
            }
        }
        Log.i(
            TAG,
            "perf: save ${if (fast) "appended" else "via PdfBox"} ${plans.sumOf { it.items.size }} strokes on ${plans.size} pages" +
                (if (usedImagePages.isNotEmpty()) ", images on ${usedImagePages.size} pages" else "") +
                " in ${(System.nanoTime() - t0) / 1_000_000} ms",
        )
        // Only after the file was replaced: the index and structure now describe the new file.
        path = result.path
        version = result.version
        structure = after
        index.commit(used, written, strokes)
        savedImages = imagesByPage
        return result
    }

    /** True if [a] and [b] are the same images in the same order (identity; null treated as empty). */
    private fun sameImages(a: List<PlacedImage>?, b: List<PlacedImage>?): Boolean {
        val x = a.orEmpty(); val y = b.orEmpty()
        return x.size == y.size && x.indices.all { x[it] === y[it] }
    }

    /**
     * Saves [strokes] and [images], then inserts a page after [index]. Normally the page is
     * appended to the file directly ([PdfAppend.insertPage]) and the content below it is moved
     * down in memory, so nothing is parsed or reopened; the returned [Opened] is then the new
     * state. Null means the slow path was taken: reopen afterwards.
     */
    fun insertPageAfter(index: Int, strokes: List<Stroke>, images: List<PlacedImage>): Pair<DocumentStore.SaveResult, Opened?> {
        save(strokes, images)
        val st = structure
        val file = fs.localFile(path)
        if (st == null || !st.canInsertPages || file == null || file.length() != st.length || store.changedSince(path, version)) {
            return pageOperation { NotebookPages.insertAfter(it, index) } to null
        }
        val t0 = System.nanoTime()
        var after: PdfStructure? = null
        val result = store.save(path, version) { out, conflict ->
            if (conflict) {
                // Changed elsewhere after all: the conflict copy must be complete on its own.
                load { doc, length, source ->
                    NotebookPages.insertAfter(doc, index)
                    source().useRead { PdfSave.incremental(doc, it, length, out) }
                }
            } else {
                file.inputStream().use { input -> copyExactly(input, out, st.length) }
                after = PdfAppend.insertPage(st, index, out)
            }
        }
        path = result.path
        version = result.version
        val next = after
        if (next == null) {
            structure = null
            return result to null
        }
        structure = next
        val opened = shiftForInsertedPage(index, next.pages[index + 1], strokes, images)
        Log.i(TAG, "perf: page inserted directly in ${(System.nanoTime() - t0) / 1_000_000} ms")
        return result to opened
    }

    /** The content after a page was inserted after page [after]: the pages below move down by the new page. */
    private fun shiftForInsertedPage(after: Int, page: PdfStructure.Page, strokes: List<Stroke>, images: List<PlacedImage>): Opened {
        val box = page.mediaBox!!.trim('[', ']').split(' ').map { it.toFloat() }
        val sizes = layout.slots.map { it.width to it.height }.toMutableList().apply { add(after + 1, (box[2] - box[0]) to (box[3] - box[1])) }
        val l = PageLayout(sizes)
        val dy = l.slots[after + 1].height + l.gap
        val moved = IdentityHashMap<Stroke, Stroke>()
        val below = strokes.filter { pageOf(it) > after }
        if (below.isNotEmpty()) {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val tasks = below.chunked(CHUNK).map { chunk -> pool.submit(Callable { chunk.map { it to StrokeOps.translate(it, 0f, dy) } }) }
                for (t in tasks) for ((old, new) in t.get()) moved[old] = new
            } finally {
                pool.shutdown()
            }
        }
        val movedImages = IdentityHashMap<PlacedImage, PlacedImage>()
        for (img in images) if (pageOfImage(img) > after) movedImages[img] = img.movedBy(0f, dy)
        index.insertPage(after + 1, moved)
        savedImages = savedImages.entries.associate { (p, list) ->
            (if (p > after) p + 1 else p) to list.map { movedImages[it] ?: it }
        }
        layout = l
        return Opened(l, strokes.map { moved[it] ?: it }, images.map { movedImages[it] ?: it }, rotatedPages)
    }

    /** The notebook's page pattern; null when it cannot be changed (other PDFs, unusual files). */
    val background: PdfStructure.Background? get() = structure?.background

    /**
     * Saves, then restyles every page's pattern. Normally the shared background is replaced by an
     * appended update; true means the slow path was taken and the file must be reopened.
     */
    fun setBackground(style: NotebookFactory.Style, spacingMm: Float, strokes: List<Stroke>, images: List<PlacedImage>): Pair<DocumentStore.SaveResult, Boolean> {
        save(strokes, images)
        val st = structure
        val file = fs.localFile(path)
        if (st?.background?.ref == null || file == null || file.length() != st.length || store.changedSince(path, version)) {
            return pageOperation { NotebookPages.setBackground(it, style, spacingMm) } to true
        }
        var after: PdfStructure? = null
        val result = store.save(path, version) { out, conflict ->
            if (conflict) {
                load { doc, length, source ->
                    NotebookPages.setBackground(doc, style, spacingMm)
                    source().useRead { PdfSave.incremental(doc, it, length, out) }
                }
            } else {
                file.inputStream().use { input -> copyExactly(input, out, st.length) }
                after = PdfAppend.setBackground(st, style, spacingMm, out)
            }
        }
        path = result.path
        version = result.version
        structure = after
        return result to (after == null)
    }

    /** Deletes page [index] with its content (other pages are saved first). Reopen afterwards. */
    fun deletePage(index: Int, strokes: List<Stroke>, images: List<PlacedImage>): DocumentStore.SaveResult {
        save(strokes.filter { pageOf(it) != index }, images.filter { pageOfImage(it) != index })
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

    private fun pageOfImage(img: PlacedImage): Int = layout.pageAt(img.y)

    /** The stroke in page units, with its outline (only for strokes that are not in the file yet). */
    private fun convert(s: Stroke, page: Int): PdfInk.PageStroke {
        val dy = -layout.slots[page].top
        return PdfInk.PageStroke(layout.shift(InkConvert.toModel(s), dy), InkConvert.outlines(s).map { layout.shift(it, dy) })
    }

    /** The image in page-local units, with its original (never re-encoded) JPEG bytes. */
    private fun convertImage(img: PlacedImage, page: Int): PdfImage.PlacedImage {
        val top = layout.slots[page].top
        return PdfImage.PlacedImage(img.x, img.y - top, img.width, img.height, img.rotation, img.jpeg)
    }

    private companion object {
        const val TAG = "InkNotes"
        const val CHUNK = 64
    }
}
