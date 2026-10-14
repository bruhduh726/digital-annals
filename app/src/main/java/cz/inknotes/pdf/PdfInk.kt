package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import cz.inknotes.model.InkStroke
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Handwriting stored in a PDF as standard `/Ink` annotations, so it shows (and can be selected or
 * deleted) in any PDF reader:
 *  - `/AP` appearance stream with the filled stroke outline (pressure-dependent width)
 *  - `/InkList` with the centre line, for readers that regenerate appearances
 *  - `/InkNotesData` (custom key, ignored by other readers): a compressed stream with the exact
 *    stroke JSON (points, pressure, brush), so InkNotes restores editable strokes.
 *
 * Page coordinates ("page units") are PDF points with the origin at the top-left of the visible
 * page (crop box) and y pointing down, like the canvas. Rotated pages are not handled yet (M5).
 */
object PdfInk {

    /** A stroke to write: the file-format stroke plus its outline polygons, both in page units. */
    class PageStroke(val stroke: InkStroke, val outlines: List<FloatArray>)

    private val DATA_KEY = COSName.getPDFName("InkNotesData")
    private const val AUTHOR = "InkNotes"
    private val json = Json { ignoreUnknownKeys = true }

    /** Strokes InkNotes wrote on [pageIndex], in z-order. Foreign ink annotations are skipped. */
    fun read(doc: PDDocument, pageIndex: Int): List<InkStroke> =
        doc.getPage(pageIndex).annotations.mapNotNull { a ->
            dataOf(a)?.let { runCatching { json.decodeFromString(InkStroke.serializer(), it) }.getOrNull() }
        }

    /**
     * Makes the InkNotes strokes on [pageIndex] equal to [strokes]. Annotations of unchanged strokes
     * are kept as they are, so [PDDocument.saveIncremental] appends only new strokes and the
     * updated page and annotation list; other apps' annotations are left alone.
     *
     * @return false if the page already had exactly these strokes (then skip saving).
     */
    fun write(doc: PDDocument, pageIndex: Int, strokes: List<PageStroke>): Boolean {
        val page = doc.getPage(pageIndex)
        val box = page.cropBox
        val existing = page.annotations
        val foreign = existing.filter { dataOf(it) == null }
        // Unchanged strokes keep their annotation object (matched by exact stroke data).
        val reusable = HashMap<String, ArrayDeque<PDAnnotation>>()
        for (a in existing) dataOf(a)?.let { reusable.getOrPut(it) { ArrayDeque() }.addLast(a) }
        val ours = strokes.mapNotNull { s ->
            val data = json.encodeToString(InkStroke.serializer(), s.stroke)
            reusable[data]?.removeFirstOrNull() ?: annotation(doc, s, data, box)
        }
        val updated = foreign + ours
        if (updated.size == existing.size && updated.indices.all { updated[it].cosObject === existing[it].cosObject }) return false
        page.annotations = updated.toMutableList()
        markForIncrementalSave(doc, page)
        return true
    }

    /** The stroke JSON stored in an InkNotes annotation, or null for other annotations. */
    private fun dataOf(a: PDAnnotation): String? = when (val d = a.cosObject.getDictionaryObject(DATA_KEY)) {
        is COSStream -> d.createInputStream().use { String(it.readBytes(), Charsets.UTF_8) }
        is COSString -> d.string
        else -> null
    }

    private fun annotation(doc: PDDocument, s: PageStroke, data: String, box: PDRectangle): PDAnnotation? {
        val polys = s.outlines.filter { it.size >= 6 }
        if (polys.isEmpty()) return null
        // Outline bounds in PDF coordinates (y up, origin at the media box).
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        val pdfPolys = polys.map { poly ->
            FloatArray(poly.size).also { out ->
                var i = 0
                while (i + 1 < poly.size) {
                    val x = box.lowerLeftX + poly[i]
                    val y = box.upperRightY - poly[i + 1]
                    out[i] = x; out[i + 1] = y
                    minX = minOf(minX, x); maxX = maxOf(maxX, x)
                    minY = minOf(minY, y); maxY = maxOf(maxY, y)
                    i += 2
                }
            }
        }
        val rect = PDRectangle(minX - 1, minY - 1, maxX - minX + 2, maxY - minY + 2)
        val argb = s.stroke.brush.argb
        val r = ((argb shr 16) and 0xFF) / 255f
        val g = ((argb shr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val alpha = ((argb ushr 24) and 0xFF) / 255f

        val dict = COSDictionary()
        dict.setName(COSName.TYPE, "Annot")
        dict.setName(COSName.SUBTYPE, "Ink")
        dict.setItem(COSName.RECT, rect.cosArray)
        dict.setInt(COSName.F, 4) // Print
        dict.setString(COSName.NM, "inknotes-" + UUID.randomUUID())
        dict.setString(COSName.T, AUTHOR)
        dict.setString(COSName.M, pdfDate(Date()))
        dict.setItem(COSName.C, floats(r, g, b))
        if (alpha < 1f) dict.setFloat(COSName.CA, alpha)
        val bs = COSDictionary().apply { setFloat(COSName.W, s.stroke.brush.size) }
        dict.setItem(COSName.BS, bs)
        // Centre line for readers that regenerate the appearance from /InkList.
        val ink = COSArray()
        ink.add(COSArray().apply {
            for (i in 0 until s.stroke.size) {
                add(COSFloat(box.lowerLeftX + s.stroke.x[i]))
                add(COSFloat(box.upperRightY - s.stroke.y[i]))
            }
        })
        dict.setItem(COSName.getPDFName("InkList"), ink)
        dict.setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, appearance(doc, rect, pdfPolys, r, g, b, alpha)) })
        // Compressed stream: the stroke JSON shrinks to about a quarter.
        dict.setItem(DATA_KEY, doc.document.createCOSStream().also { st -> st.createOutputStream(COSName.FLATE_DECODE).use { it.write(data.toByteArray(Charsets.UTF_8)) } })
        return PDAnnotation.createAnnotation(dict)
    }

    // Streams come from the document's scratch file: a bare COSStream() creates its own scratch
    // file, which reserves ~400 KB up front, so a few hundred new strokes ran out of memory.

    /** Form XObject filling the outline polygons; BBox equals the annotation rect, so no matrix. */
    private fun appearance(doc: PDDocument, rect: PDRectangle, polys: List<FloatArray>, r: Float, g: Float, b: Float, alpha: Float): COSStream {
        val sb = StringBuilder()
        if (alpha < 1f) sb.append("/GS0 gs\n")
        sb.append(n(r)).append(' ').append(n(g)).append(' ').append(n(b)).append(" rg\n")
        for (p in polys) {
            sb.append(n(p[0])).append(' ').append(n(p[1])).append(" m\n")
            var i = 2
            while (i + 1 < p.size) {
                sb.append(n(p[i])).append(' ').append(n(p[i + 1])).append(" l\n")
                i += 2
            }
            sb.append("h\n")
        }
        sb.append("f\n")
        val stream = doc.document.createCOSStream()
        stream.setName(COSName.TYPE, "XObject")
        stream.setName(COSName.SUBTYPE, "Form")
        stream.setItem(COSName.BBOX, rect.cosArray)
        if (alpha < 1f) {
            val gs = COSDictionary().apply { setName(COSName.TYPE, "ExtGState"); setFloat(COSName.CA_NS, alpha); setFloat(COSName.CA, alpha) }
            stream.setItem(COSName.RESOURCES, COSDictionary().apply {
                setItem(COSName.EXT_G_STATE, COSDictionary().apply { setItem(COSName.getPDFName("GS0"), gs) })
            })
        }
        stream.createOutputStream(COSName.FLATE_DECODE).use { it.write(sb.toString().toByteArray(Charsets.US_ASCII)) }
        return stream
    }

    /**
     * Incremental saves only write objects flagged as updated, and there must be a flagged path from
     * the catalog to each changed object: catalog -> page tree nodes -> page -> annotation array.
     */
    private fun markForIncrementalSave(doc: PDDocument, page: PDPage) {
        doc.documentCatalog.cosObject.isNeedToBeUpdated = true
        var node: COSDictionary? = page.cosObject
        while (node != null) {
            node.isNeedToBeUpdated = true
            node = node.getDictionaryObject(COSName.PARENT) as? COSDictionary
        }
        (page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray)?.isNeedToBeUpdated = true
    }

    private fun floats(vararg v: Float) = COSArray().apply { v.forEach { add(COSFloat(it)) } }

    /** Compact number for content streams: up to 2 decimals. */
    private fun n(v: Float): String {
        val r = Math.round(v * 100f) / 100f
        return if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()
    }

    private fun pdfDate(d: Date): String =
        "D:" + SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(d) + "Z"
}
