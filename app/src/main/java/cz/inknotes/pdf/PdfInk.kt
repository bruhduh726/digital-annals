package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import cz.inknotes.model.InkStroke
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Handwriting stored in a PDF as standard `/Ink` annotations ([InkAnnotation]), so it shows (and
 * can be selected or deleted) in any PDF reader, with the exact stroke data in `/InkNotesData` for
 * InkNotes. A stroke never changes once written (edits create new strokes), so its `/NM` name
 * identifies its annotation across saves without decoding the data.
 *
 * Page coordinates ("page units") are PDF points with the origin at the top-left of the visible
 * page (crop box) and y pointing down, like the canvas. Rotated pages are not handled yet (M5).
 */
object PdfInk {

    /** A stroke to write: the file-format stroke plus its outline polygons, both in page units. */
    class PageStroke(val stroke: InkStroke, val outlines: List<FloatArray>)

    /** An InkNotes annotation as stored: its name and its stroke JSON (decode with [decode]). */
    class Stored(val name: String?, val json: String)

    /** One stroke of a page to write. */
    sealed interface Item {
        /** A stroke already in the file under [name]; [fallback] converts it if it is not there. */
        class Keep(val name: String, val fallback: () -> PageStroke) : Item

        class New(val stroke: PageStroke) : Item
    }

    /** @property names the annotation name of each written item, in order. */
    class Written(val changed: Boolean, val names: List<String>)

    private val DATA_KEY = InkAnnotation.DATA_KEY
    const val NAME_PREFIX = "inknotes-"
    private val json = Json { ignoreUnknownKeys = true }

    /** The InkNotes annotations of [pageIndex] in z-order, undecoded (foreign annotations skipped). */
    fun readStored(doc: PDDocument, pageIndex: Int): List<Stored> =
        doc.getPage(pageIndex).annotations.mapNotNull { a ->
            dataOf(a)?.let { Stored(a.annotationName, it) }
        }

    fun decode(data: String): InkStroke? = runCatching { json.decodeFromString(InkStroke.serializer(), data) }.getOrNull()

    /** Strokes InkNotes wrote on [pageIndex], in z-order. */
    fun read(doc: PDDocument, pageIndex: Int): List<InkStroke> = readStored(doc, pageIndex).mapNotNull { decode(it.json) }

    /**
     * Makes the InkNotes strokes on [pageIndex] equal to [items], in order. Kept annotations are
     * reused as they are, so [PDDocument.saveIncremental] appends only new strokes plus the page
     * and its annotation list; other apps' annotations are left alone.
     */
    fun write(doc: PDDocument, pageIndex: Int, items: List<Item>): Written {
        val page = doc.getPage(pageIndex)
        val box = page.cropBox
        val existing = page.annotations
        val foreign = existing.filter { !isOurs(it) }
        val byName = HashMap<String, ArrayDeque<PDAnnotation>>()
        for (a in existing) if (isOurs(a)) a.annotationName?.let { byName.getOrPut(it) { ArrayDeque() }.addLast(a) }
        val names = ArrayList<String>(items.size)
        val ours = ArrayList<PDAnnotation>(items.size)
        for (item in items) {
            val reused = (item as? Item.Keep)?.let { byName[it.name]?.removeFirstOrNull() }
            if (reused != null) {
                ours += reused
                names += (item as Item.Keep).name
                continue
            }
            val stroke = when (item) {
                is Item.Keep -> item.fallback()
                is Item.New -> item.stroke
            }
            val name = NAME_PREFIX + UUID.randomUUID()
            ours += InkAnnotation.of(stroke, name, box.lowerLeftX, box.upperRightY).toCos(doc)
            names += name
        }
        val updated = foreign + ours
        val changed = updated.size != existing.size || updated.indices.any { updated[it].cosObject !== existing[it].cosObject }
        if (changed) {
            // The list as its own object, so later saves can replace just the list (PdfAppend).
            val array = COSArray().apply { updated.forEach { add(it.cosObject) } }
            page.cosObject.setItem(COSName.ANNOTS, COSObject(array))
            markForIncrementalSave(doc, page)
        }
        return Written(changed, names)
    }

    /** Convenience for new strokes only (tests, new documents). */
    fun writeNew(doc: PDDocument, pageIndex: Int, strokes: List<PageStroke>): Written =
        write(doc, pageIndex, strokes.map { Item.New(it) })

    private fun isOurs(a: PDAnnotation) = a.cosObject.containsKey(DATA_KEY)

    /** The stroke JSON stored in an InkNotes annotation, or null for other annotations. */
    private fun dataOf(a: PDAnnotation): String? = when (val d = a.cosObject.getDictionaryObject(DATA_KEY)) {
        is COSStream -> d.createInputStream().use { String(it.readBytes(), Charsets.UTF_8) }
        is COSString -> d.string
        else -> null
    }

    /**
     * Incremental saves only write objects flagged as updated, and there must be a flagged path from
     * the catalog to each changed object: catalog -> page tree nodes -> page -> annotation array.
     */
    internal fun markForIncrementalSave(doc: PDDocument, page: PDPage) {
        doc.documentCatalog.cosObject.isNeedToBeUpdated = true
        var node: COSDictionary? = page.cosObject
        while (node != null) {
            node.isNeedToBeUpdated = true
            node = node.getDictionaryObject(COSName.PARENT) as? COSDictionary
        }
        (page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray)?.isNeedToBeUpdated = true
    }
}
