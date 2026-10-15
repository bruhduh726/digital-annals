package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSObjectKey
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
    )

    /** The structure after [a] was appended. */
    fun after(a: PdfAppend.Appended) = PdfStructure(
        length = a.length,
        startXref = a.startXref,
        nextNumber = a.nextNumber,
        root = root,
        info = info,
        firstId = firstId,
        pages = pages.mapIndexed { i, p -> a.pages[i]?.let { Page(p.llx, p.ury, p.annotsRef, it) } ?: p },
    )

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
            val pages = (0 until doc.numberOfPages).map { i -> pageOf(doc.getPage(i).cosObject, doc.getPage(i).cropBox.let { it.lowerLeftX to it.upperRightY }, ref) }
            val highest = maxOf(cos.xrefTable.keys.maxOfOrNull { it.number } ?: 0L, keys.values.maxOfOrNull { it.number } ?: 0L)
            return PdfStructure(
                length = length,
                startXref = startXref,
                nextNumber = highest + 1,
                root = root,
                info = ref(trailer.getItem(COSName.INFO)),
                firstId = ((trailer.getDictionaryObject(COSName.ID) as? COSArray)?.getObject(0) as? COSString)?.bytes,
                pages = pages,
            )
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
