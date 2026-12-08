package cz.inknotes.pdf

import java.io.OutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.Deflater

/**
 * Appends an incremental update with new ink annotations and new versions of the changed pages'
 * annotation lists, written directly from a [PdfStructure] — no parsing, so a save costs the
 * same for a notebook with 50 or 50,000 strokes. The caller has already copied the original
 * [PdfStructure.length] bytes to the output.
 */
object PdfAppend {

    /** The strokes of one page to write, in z-order (as [PdfInk.write]). */
    class PageUpdate(val page: Int, val items: List<PdfInk.Item>)

    /** Result: the annotation names per update, and the structure after the update. */
    class Appended(val names: List<List<String>>, val pages: Map<Int, List<PdfStructure.Annot>>, val startXref: Long, val nextNumber: Long, val length: Long)

    /** Writes indirect objects and records their offsets. */
    class Writer internal constructor(private val out: OutputStream, private var pos: Long, private var next: Long) {
        val offsets = sortedMapOf<Long, Pair<Long, Int>>()

        fun newNumber(): Long = next++
        val nextNumber get() = next
        val position get() = pos

        fun obj(number: Long, body: String, generation: Int = 0) {
            offsets[number] = pos to generation
            raw("$number $generation obj\n$body\nendobj\n")
        }

        fun stream(number: Long, dict: String, data: ByteArray) {
            offsets[number] = pos to 0
            raw("$number 0 obj\n<< /Length ${data.size} /Filter /FlateDecode ${dict} >>\nstream\r\n")
            out.write(data); pos += data.size
            raw("\r\nendstream\nendobj\n")
        }

        fun raw(s: String) {
            val b = s.toByteArray(Charsets.ISO_8859_1)
            out.write(b); pos += b.size
        }
    }

    fun append(structure: PdfStructure, updates: List<PageUpdate>, out: OutputStream): Appended {
        val w = Writer(out, structure.length, structure.nextNumber)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        try {
            w.raw("\n")
            val names = ArrayList<List<String>>()
            val pages = HashMap<Int, List<PdfStructure.Annot>>()
            for (u in updates) {
                val page = structure.pages[u.page]
                check(structure.canAppendTo(u.page)) { "page ${u.page} needs a full save" }
                val existing = page.annots!!
                val byName = HashMap<String, ArrayDeque<PdfStructure.Annot>>()
                for (a in existing) if (a.ours && a.name != null) byName.getOrPut(a.name) { ArrayDeque() }.addLast(a)
                val ours = ArrayList<PdfStructure.Annot>()
                val pageNames = ArrayList<String>()
                for (item in u.items) {
                    val reused = (item as? PdfInk.Item.Keep)?.let { byName[it.name]?.removeFirstOrNull() }
                    if (reused != null) {
                        ours += reused; pageNames += reused.name!!
                        continue
                    }
                    val stroke = when (item) {
                        is PdfInk.Item.Keep -> item.fallback()
                        is PdfInk.Item.New -> item.stroke
                    }
                    val name = PdfInk.NAME_PREFIX + UUID.randomUUID()
                    val num = InkAnnotation.of(stroke, name, page.llx, page.ury).writeTo(w, deflater)
                    ours += PdfStructure.Annot(PdfStructure.Ref(num, 0), name, true)
                    pageNames += name
                }
                // Other apps' annotations first, then ours in z-order (as PdfInk.write).
                val updated = existing.filter { !it.ours } + ours
                val ref = page.annotsRef!!
                w.obj(ref.number, updated.joinToString(" ", "[", "]") { it.ref.toString() }, ref.generation)
                names += pageNames
                pages[u.page] = updated
            }
            val (xref, size) = finish(structure, w)
            out.flush()
            return Appended(names, pages, xref, size, w.position)
        } finally {
            deflater.end()
        }
    }

    /**
     * Inserts an empty page after page [after] (same size; in InkNotes notebooks with the shared
     * background, as [NotebookPages.insertAfter]) by writing the new page, its empty annotation
     * list and the page tree node again. Requires [PdfStructure.canInsertPages]. Returns the
     * structure after the update.
     */
    fun insertPage(structure: PdfStructure, after: Int, out: OutputStream): PdfStructure {
        check(structure.canInsertPages) { "the page tree needs a full save" }
        val tree = structure.tree!!
        val ref = structure.pages[after]
        val w = Writer(out, structure.length, structure.nextNumber)
        w.raw("\n")
        val pageNumber = w.newNumber()
        val annotsNumber = w.newNumber()
        val page = StringBuilder("<< /Type /Page /Parent ").append(tree.node).append(" /MediaBox ").append(ref.mediaBox)
        tree.contents?.let { page.append(" /Contents ").append(it) }
        tree.resources?.let { page.append(" /Resources ").append(it) }
        page.append(" /Annots ").append(annotsNumber).append(" 0 R >>")
        w.obj(pageNumber, page.toString())
        w.obj(annotsNumber, "[]")
        val newPage = PdfStructure.Ref(pageNumber, 0)
        val kids = structure.pages.map { it.ref!! }.toMutableList().apply { add(after + 1, newPage) }
        w.obj(tree.node.number, "<< ${tree.entries} /Kids ${kids.joinToString(" ", "[", "]")} /Count ${kids.size} >>", tree.node.generation)
        val (xref, size) = finish(structure, w)
        out.flush()
        val box = ref.mediaBox!!.trim('[', ']').split(' ').map { it.toFloat() }
        val pages = structure.pages.toMutableList().apply {
            add(after + 1, PdfStructure.Page(box[0], box[3], PdfStructure.Ref(annotsNumber, 0), emptyList(), newPage, ref.mediaBox))
        }
        return PdfStructure(w.position, xref, size, structure.root, structure.info, structure.firstId, pages, tree, structure.background)
    }

    /**
     * Restyles every page of a notebook by writing its shared background Form XObject again
     * (same object number) with new drawing instructions. Requires [PdfStructure.background]
     * with a form ([NotebookPages.addBackground] gives blank notebooks one). Returns the structure after the update.
     */
    fun setBackground(structure: PdfStructure, style: NotebookFactory.Style, spacingMm: Float, out: OutputStream): PdfStructure {
        val bg = structure.background
        val ref = bg?.ref ?: error("no background form to replace")
        val w = Writer(out, structure.length, structure.nextNumber)
        w.raw("\n")
        val content = NotebookFactory.backgroundContent(bg.width, bg.height, style, spacingMm)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        val data = try {
            deflater.setInput(content); deflater.finish()
            val buf = java.io.ByteArrayOutputStream(content.size / 4 + 64)
            val chunk = ByteArray(8192)
            while (!deflater.finished()) buf.write(chunk, 0, deflater.deflate(chunk))
            buf.toByteArray()
        } finally {
            deflater.end()
        }
        val marks = "/InkNotesStyle /${style.name} /InkNotesSpacing ${InkAnnotation.num(spacingMm)}"
        w.stream(ref.number, "${bg.entries} $marks", data)
        val (xref, size) = finish(structure, w)
        out.flush()
        return structure.withBackground(PdfStructure.Background(ref, bg.entries, style, spacingMm, bg.width, bg.height), w.position, xref, size)
    }

    /** Writes the cross-reference section and trailer for what [w] wrote; returns its offset and /Size. */
    private fun finish(structure: PdfStructure, w: Writer): Pair<Long, Long> {
        val size = maxOf(w.nextNumber, (w.offsets.lastKey() ?: 0L) + 1)
        val xref = w.position
        val sb = StringBuilder("xref\n")
        // Subsections of consecutive object numbers.
        val entries = w.offsets.entries.toList()
        var i = 0
        while (i < entries.size) {
            var j = i
            while (j + 1 < entries.size && entries[j + 1].key == entries[j].key + 1) j++
            sb.append(entries[i].key).append(' ').append(j - i + 1).append('\n')
            for (k in i..j) sb.append(String.format(java.util.Locale.US, "%010d %05d n\r\n", entries[k].value.first, entries[k].value.second))
            i = j + 1
        }
        sb.append("trailer\n<< /Size ").append(size).append(" /Root ").append(structure.root)
        structure.info?.let { sb.append(" /Info ").append(it) }
        structure.firstId?.let { id -> sb.append(" /ID [<").append(hex(id)).append("> <").append(hex(newId())).append(">]") }
        sb.append(" /Prev ").append(structure.startXref).append(" >>\nstartxref\n").append(xref).append("\n%%EOF\n")
        w.raw(sb.toString())
        return xref to size
    }

    private fun newId() = ByteArray(16).also { SecureRandom().nextBytes(it) }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }
}
