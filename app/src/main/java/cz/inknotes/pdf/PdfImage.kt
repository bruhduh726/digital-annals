package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import java.util.UUID

/**
 * Images placed on a notebook page, stored as standard `/Stamp` annotations (shown by any PDF
 * reader) whose appearance draws an embedded JPEG, marked ours with a custom `/InkNotesImage`
 * boolean. Page units are PDF points with the origin at the top-left of the crop box, like ink
 * ([PdfInk]). A page's images are few, so a save simply replaces all of a changed page's InkNotes
 * images (no per-image diffing); the JPEG bytes are embedded as given and read back unchanged
 * (via the stream's raw bytes), so repeated saves never recompress them.
 */
object PdfImage {

    /** One placed image: its rectangle in page units and its JPEG bytes, embedded as-is. */
    class PlacedImage(val x: Float, val y: Float, val width: Float, val height: Float, val jpeg: ByteArray)

    private val MARKER = COSName.getPDFName("InkNotesImage")
    private const val AUTHOR = "InkNotes"
    private const val NAME_PREFIX = "inknotes-image-"

    /** The images InkNotes placed on [pageIndex], in z-order (other apps' stamps are skipped). */
    fun read(doc: PDDocument, pageIndex: Int): List<PlacedImage> {
        val page = doc.getPage(pageIndex)
        val box = page.cropBox
        return page.annotations.mapNotNull { a -> readOne(a, box) }
    }

    private fun readOne(a: PDAnnotation, box: PDRectangle): PlacedImage? {
        if (!a.cosObject.getBoolean(MARKER, false)) return null
        val rect = a.rectangle ?: return null
        val form = (a.cosObject.getDictionaryObject(COSName.AP) as? COSDictionary)
            ?.getDictionaryObject(COSName.N) as? COSStream ?: return null
        val resources = form.getDictionaryObject(COSName.RESOURCES) as? COSDictionary ?: return null
        val xobjects = resources.getDictionaryObject(COSName.XOBJECT) as? COSDictionary ?: return null
        // The image is usually stored as an indirect reference (COSObject), since it is its own object.
        val image = xobjects.getValues().asSequence()
            .map { if (it is com.tom_roush.pdfbox.cos.COSObject) it.getObject() else it }
            .filterIsInstance<COSStream>().firstOrNull() ?: return null
        val jpeg = image.createRawInputStream().use { it.readBytes() }
        val x = rect.lowerLeftX - box.lowerLeftX
        val y = box.upperRightY - rect.upperRightY
        return PlacedImage(x, y, rect.width, rect.height, jpeg)
    }

    /** Replaces the page's InkNotes images with [images]; other annotations (ink, other apps') are kept. */
    fun write(doc: PDDocument, pageIndex: Int, images: List<PlacedImage>) {
        val page = doc.getPage(pageIndex)
        val box = page.cropBox
        val kept = page.annotations.filter { !it.cosObject.getBoolean(MARKER, false) }
        val updated = kept + images.map { annotation(doc, it, box) }
        page.cosObject.setItem(COSName.ANNOTS, COSArray().apply { updated.forEach { add(it.cosObject) } })
        PdfInk.markForIncrementalSave(doc, page)
    }

    private fun annotation(doc: PDDocument, img: PlacedImage, box: PDRectangle): PDAnnotation {
        val llx = box.lowerLeftX + img.x
        val ury = box.upperRightY - img.y
        val rect = PDRectangle(llx, ury - img.height, img.width, img.height)

        val image = JPEGFactory.createFromByteArray(doc, img.jpeg)
        val resources = PDResources()
        val imageName = resources.add(image)

        val form = doc.document.createCOSStream()
        form.setName(COSName.TYPE, "XObject")
        form.setName(COSName.SUBTYPE, "Form")
        form.setItem(COSName.BBOX, rect.cosArray)
        form.setItem(COSName.RESOURCES, resources.cosObject.also { it.isDirect = true })
        val content = "q ${n(img.width)} 0 0 ${n(img.height)} ${n(llx)} ${n(rect.lowerLeftY)} cm /$imageName Do Q"
        form.createOutputStream(COSName.FLATE_DECODE).use { it.write(content.toByteArray(Charsets.US_ASCII)) }

        val dict = COSDictionary()
        dict.setName(COSName.TYPE, "Annot")
        dict.setName(COSName.SUBTYPE, "Stamp")
        dict.setItem(COSName.RECT, rect.cosArray)
        dict.setInt(COSName.F, 4) // Print
        dict.setString(COSName.NM, NAME_PREFIX + UUID.randomUUID())
        dict.setString(COSName.T, AUTHOR)
        dict.setBoolean(MARKER, true)
        dict.setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, form); isDirect = true })
        return PDAnnotation.createAnnotation(dict)
    }

    /** Compact number for content streams and rectangles: up to 2 decimals. */
    private fun n(v: Float): String {
        val r = Math.round(v * 100f) / 100f
        return if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()
    }
}
