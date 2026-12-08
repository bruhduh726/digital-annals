package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSObjectKey
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument

/**
 * What [PdfAppend] needs to append an update to a PDF without parsing it again: where the last
 * cross-reference table is, the next free object number, the trailer entries, and for every page
 * the object holding its annotation list and the annotations in it. Recorded when the file is
 * opened ([scan]) and kept current after each save.
 */
class PdfStructure(
    /** File length; the next update starts here. */
    var length: Long,
    var startXref: Long,
    var nextNumber: Long,
    val root: Ref,
    val info: Ref?,
    val firstId: ByteArray?,
    val pages: List<Page>,
    /** For appending a new page directly; null when the page tree is not a single flat node. */
    val tree: PageTree? = null,
    /** The page pattern of an InkNotes notebook; null for other PDFs. */
    val background: Background? = null,
) {
    data class Ref(val number: Long, val generation: Int) {
        override fun toString() = "$number $generation R"
    }

    /** An annotation in a page's list; [name] and [ours] only for InkNotes annotations. */
    data class Annot(val ref: Ref, val name: String?, val ours: Boolean)

    class Page(
        /** Crop box values mapping page units to PDF coordinates. */
        val llx: Float,
        val ury: Float,
        /** The indirect /Annots array, or null if the page has none or a direct one. */
        var annotsRef: Ref?,
        /** The page's annotations, or null if some are not indirect objects (cannot be listed by reference). */
        var annots: List<Annot>?,
        /** The page object itself (null if unknown, e.g. a page tree with intermediate nodes). */
        val ref: Ref? = null,
        /** Its media box as PDF text, e.g. `[0 0 595.28 841.89]`, for inserting a page of the same size. */
        val mediaBox: String? = null,
    )

    /**
     * The single /Pages node holding every page as a kid, written again (same object number) with
     * a new /Kids list when a page is inserted. [entries] are its other entries as PDF text.
     * [contents] and [resources] are the notebook background that new pages share (see
     * [NotebookPages.insertAfter]); null for other PDFs, whose new pages are blank.
     */
    class PageTree(val node: Ref, val entries: String, val contents: Ref?, val resources: String?)

    /**
     * A notebook's page pattern: the Form XObject all pages draw ([ref], with its other dictionary
     * entries as PDF text), replaced in place to restyle every page at once. [ref] is null for a
     * notebook created blank, which has none yet.
     */
    class Background(val ref: Ref?, val entries: String?, val style: NotebookFactory.Style, val spacingMm: Float, val width: Float, val height: Float)

    fun withBackground(b: Background, length: Long, startXref: Long, nextNumber: Long) =
        PdfStructure(length, startXref, nextNumber, root, info, firstId, pages, tree, b)

    /** The structure after [a] was appended. */
    fun after(a: PdfAppend.Appended) = PdfStructure(
        length = a.length,
        startXref = a.startXref,
        nextNumber = a.nextNumber,
        root = root,
        info = info,
        firstId = firstId,
        pages = pages.mapIndexed { i, p -> a.pages[i]?.let { Page(p.llx, p.ury, p.annotsRef, it, p.ref, p.mediaBox) } ?: p },
        tree = tree,
        background = background,
    )

    /** True if a page can be inserted after any page by [PdfAppend.insertPage]. */
    val canInsertPages: Boolean get() = tree != null && pages.all { it.ref != null && it.mediaBox != null && it.annots != null }

    /** True if [PdfAppend] can update [page] (its annotation list is an indirect object of references). */
    fun canAppendTo(page: Int): Boolean = pages.getOrNull(page)?.let { it.annotsRef != null && it.annots != null } == true

    companion object {
        private val DATA_KEY = COSName.getPDFName("InkNotesData")

        /**
         * Records the structure of [doc], loaded from a file of [length] bytes; null if updates
         * cannot be appended directly (cross-reference streams, encryption).
         */
        fun scan(doc: PDDocument, length: Long): PdfStructure? = scan(doc, length, doc.document.startXref, emptyMap())

        /** The structure after [saved] was written for [doc] (objects created since loading get PdfBox's numbers). */
        fun afterSave(doc: PDDocument, saved: PdfSave.Saved): PdfStructure? = scan(doc, saved.length, saved.startXref, saved.keys)

        private fun scan(doc: PDDocument, length: Long, startXref: Long, keys: Map<COSBase, COSObjectKey>): PdfStructure? {
            val cos = doc.document
            if (cos.isXRefStream || doc.isEncrypted) return null
            val ref = { item: COSBase? -> refOf(item, keys) }
            val trailer = cos.trailer
            val root = ref(trailer.getItem(COSName.ROOT)) ?: return null
            val tree = treeOf(doc, ref)
            val pages = (0 until doc.numberOfPages).map { i ->
                val page = doc.getPage(i)
                pageOf(page.cosObject, page.cropBox.let { it.lowerLeftX to it.upperRightY }, ref)
                    .let { p -> Page(p.llx, p.ury, p.annotsRef, p.annots, tree?.second?.getOrNull(i), PdfText.rect(page.mediaBox)) }
            }
            val highest = maxOf(cos.xrefTable.keys.maxOfOrNull { it.number } ?: 0L, keys.values.maxOfOrNull { it.number } ?: 0L)
            return PdfStructure(
                length = length,
                startXref = startXref,
                nextNumber = highest + 1,
                root = root,
                info = ref(trailer.getItem(COSName.INFO)),
                firstId = ((trailer.getDictionaryObject(COSName.ID) as? COSArray)?.getObject(0) as? COSString)?.bytes,
                pages = pages,
                tree = tree?.first,
                background = backgroundOf(doc, ref),
            )
        }

        private fun backgroundOf(doc: PDDocument, ref: (COSBase?) -> Ref?): Background? {
            if (!NotebookFactory.isNotebook(doc) || doc.numberOfPages == 0) return null
            val first = doc.getPage(0)
            val w = first.mediaBox.width
            val h = first.mediaBox.height
            val xobjects = (first.cosObject.getDictionaryObject(COSName.RESOURCES) as? COSDictionary)
                ?.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
            val item = xobjects?.keySet()?.map { xobjects.getItem(it) }?.firstOrNull { item ->
                val o = if (item is COSObject) item.getObject() else item
                o is COSStream && o.getCOSName(COSName.SUBTYPE) == COSName.FORM
            } ?: return Background(null, null, NotebookFactory.Style.BLANK, 5f, w, h)
            val form = (if (item is COSObject) item.getObject() else item) as? COSStream ?: return null
            val formRef = ref(item)?.takeIf { it.generation == 0 } ?: return null
            val (style, spacing) = NotebookFactory.styleOf(form, { form.createInputStream().use { String(it.readBytes(), Charsets.ISO_8859_1) } }, h) ?: return null
            val entries = StringBuilder()
            for ((key, value) in form.entrySet()) {
                if (key in BACKGROUND_REWRITTEN) continue
                entries.append(PdfText.of(key) ?: return null).append(' ').append(PdfText.of(value, ref) ?: return null).append(' ')
            }
            return Background(formRef, entries.toString().trim(), style, spacing, w, h)
        }

        /** Entries written anew when a background is replaced (see [PdfAppend.setBackground]). */
        private val BACKGROUND_REWRITTEN = setOf(
            COSName.LENGTH, COSName.FILTER, COSName.DECODE_PARMS, NotebookFactory.STYLE_KEY, NotebookFactory.SPACING_KEY,
        )

        /** The page tree if it is one /Pages node listing every page by reference, and the page references. */
        private fun treeOf(doc: PDDocument, ref: (COSBase?) -> Ref?): Pair<PageTree, List<Ref>>? {
            val catalog = doc.documentCatalog.cosObject
            val nodeItem = catalog.getItem(COSName.PAGES)
            val node = ref(nodeItem) ?: return null
            val dict = (if (nodeItem is COSObject) nodeItem.getObject() else nodeItem) as? COSDictionary ?: return null
            val kids = dict.getDictionaryObject(COSName.KIDS) as? COSArray ?: return null
            if (kids.size() != doc.numberOfPages) return null
            val pageRefs = (0 until kids.size()).map { i ->
                val kid = kids.get(i)
                // Kids added since loading are the page dictionaries themselves (numbered by the save).
                val page = if (kid is COSObject) kid.getObject() else kid
                if (page !== doc.getPage(i).cosObject) return null
                ref(kid) ?: return null
            }
            val entries = StringBuilder()
            for ((key, value) in dict.entrySet()) {
                if (key == COSName.KIDS || key == COSName.COUNT) continue
                entries.append(PdfText.of(key) ?: return null).append(' ').append(PdfText.of(value, ref) ?: return null).append(' ')
            }
            var contents: Ref? = null
            var resources: String? = null
            if (NotebookFactory.isNotebook(doc)) {
                val first = doc.getPage(0).cosObject
                val c = first.getItem(COSName.CONTENTS)
                val bg = if (c is COSArray) (if (c.size() > 0) c.get(0) else null) else c
                if (bg != null) contents = ref(bg) ?: return null
                first.getItem(COSName.RESOURCES)?.let { resources = PdfText.of(it, ref) ?: return null }
            }
            return PageTree(node, entries.toString().trim(), contents, resources) to pageRefs
        }

        private fun pageOf(page: COSDictionary, box: Pair<Float, Float>, ref: (COSBase?) -> Ref?): Page {
            val item = page.getItem(COSName.ANNOTS)
            // Only a list that is its own object can be replaced alone (PdfInk.write makes it one).
            val annotsRef = if (item is COSObject) ref(item) else null
            val array = (if (item is COSObject) item.getObject() else item) as? COSArray
            val annots = when {
                item == null -> emptyList()
                array == null -> null
                else -> (0 until array.size()).map { i -> annotOf(array.get(i), ref) ?: return Page(box.first, box.second, annotsRef, null) }
            }
            return Page(box.first, box.second, annotsRef, annots)
        }

        private fun annotOf(entry: COSBase?, ref: (COSBase?) -> Ref?): Annot? {
            val r = ref(entry) ?: return null
            val dict = (if (entry is COSObject) entry.getObject() else entry) as? COSDictionary
            val ours = dict?.containsKey(DATA_KEY) == true
            return Annot(r, if (ours) dict!!.getString(COSName.NM) else null, ours)
        }

        /** The object number of [item]: parsed references carry it, objects new in this save get it from [keys]. */
        private fun refOf(item: COSBase?, keys: Map<COSBase, COSObjectKey>): Ref? {
            if (item == null) return null
            if (item is COSObject) {
                if (item.objectNumber > 0) return Ref(item.objectNumber, item.generationNumber)
                return (keys[item] ?: item.getObject()?.let { keys[it] })?.let { Ref(it.number, it.generation) }
            }
            return keys[item]?.let { Ref(it.number, it.generation) }
        }
    }
}
