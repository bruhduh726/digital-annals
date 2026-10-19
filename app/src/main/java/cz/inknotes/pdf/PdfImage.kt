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
import kotlin.math.cos
import kotlin.math.sin

/**
 * Images placed on a notebook page, stored as standard `/Stamp` annotations (shown by any PDF
 * reader) whose appearance draws an embedded JPEG, marked ours with a custom `/InkNotesImage`
 * boolean. Page units are PDF points with the origin at the top-left of the crop box, like ink
 * ([PdfInk]). A page's images are few, so a save simply replaces all of a changed page's InkNotes
 * images (no per-image diffing); the JPEG bytes are embedded as given and read back unchanged
 * (via the stream's raw bytes), so repeated saves never recompress them.
 *
 * A rotated image is placed with a general affine `cm` matrix (so any PDF reader renders it
 * rotated correctly); the exact pre-rotation [PlacedImage.width]/[PlacedImage.height] and the
 * angle are kept in two more private numbers (`/InkNotesW`/`/InkNotesH`/`/InkNotesRot`) since the
 * annotation `/Rect` becomes the rotated box's bounding box and can no longer encode them.
 */
object PdfImage {

    /** One placed image: its (pre-rotation) rectangle in page units, its angle and its JPEG bytes. */
    class PlacedImage(val x: Float, val y: Float, val width: Float, val height: Float, val rotation: Float, val jpeg: ByteArray)

    private val MARKER = COSName.getPDFName("InkNotesImage")
    private val ROTATION = COSName.getPDFName("InkNotesRot")
    private val WIDTH = COSName.getPDFName("InkNotesW")
    private val HEIGHT = COSName.getPDFName("InkNotesH")
    private const val AUTHOR = "InkNotes"
    private const val NAME_PREFIX = "inknotes-image-"

    /** The images InkNotes placed on [pageIndex], in z-order (other apps' stamps are skipped). */
    fun read(doc: PDDocument, pageIndex: Int): List<PlacedImage> {
        val page = doc.getPage(pageIndex)
        val box = page.cropBox
        return page.annotations.mapNotNull { a -> readOne(a, box) }
    }

    private fun readOne(a: PDAnnotation, box: PDRectangle): PlacedImage? {
        val dict = a.cosObject
        if (!dict.getBoolean(MARKER, false)) return null
        val rect = a.rectangle ?: return null
        val form = (dict.getDictionaryObject(COSName.AP) as? COSDictionary)
            ?.getDictionaryObject(COSName.N) as? COSStream ?: return null
        val resources = form.getDictionaryObject(COSName.RESOURCES) as? COSDictionary ?: return null
        val xobjects = resources.getDictionaryObject(COSName.XOBJECT) as? COSDictionary ?: return null
        // The image is usually stored as an indirect reference (COSObject), since it is its own object.
        val image = xobjects.getValues().asSequence()
            .map { if (it is com.tom_roush.pdfbox.cos.COSObject) it.getObject() else it }
            .filterIsInstance<COSStream>().firstOrNull() ?: return null
        val jpeg = image.createRawInputStream().use { it.readBytes() }
        val rotation = dict.getFloat(ROTATION, 0f)
        val width = dict.getFloat(WIDTH, rect.width)
        val height = dict.getFloat(HEIGHT, rect.height)
        // The AABB of a box rotated about its own centre is centred at that same centre, for any angle.
        val centerPdfX = (rect.lowerLeftX + rect.upperRightX) / 2f
        val centerPdfY = (rect.lowerLeftY + rect.upperRightY) / 2f
        val centerDocX = centerPdfX - box.lowerLeftX
        val centerDocY = box.upperRightY - centerPdfY
        return PlacedImage(centerDocX - width / 2f, centerDocY - height / 2f, width, height, rotation, jpeg)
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
        // Doc space is y-down from the crop box's top-left; PDF space is y-up from its bottom-left.
        // Build the rotated box's bottom-left corner and its "right"/"up" edge vectors in doc space,
        // then flip each into PDF space (y negates; x is unchanged) to get the placement matrix.
        val c = cos(img.rotation)
        val s = sin(img.rotation)
        val cx = img.x + img.width / 2f
        val cy = img.y + img.height / 2f
        // Bottom-left relative to centre, before rotation, in doc space (y grows down): (-w/2, +h/2).
        val blx = -img.width / 2f * c - img.height / 2f * s
        val bly = -img.width / 2f * s + img.height / 2f * c
        val bottomLeftDocX = cx + blx
        val bottomLeftDocY = cy + bly
        val rightDocX = img.width * c; val rightDocY = img.width * s
        val upDocX = img.height * s; val upDocY = -img.height * c

        val ox = bottomLeftDocX + box.lowerLeftX; val oy = box.upperRightY - bottomLeftDocY
        val ax = rightDocX; val ay = -rightDocY
        val bx = upDocX; val by = -upDocY

        val corners = arrayOf(ox to oy, ox + ax to oy + ay, ox + bx to oy + by, ox + ax + bx to oy + ay + by)
        val minX = corners.minOf { it.first }; val maxX = corners.maxOf { it.first }
        val minY = corners.minOf { it.second }; val maxY = corners.maxOf { it.second }
        val rect = PDRectangle(minX, minY, maxX - minX, maxY - minY)

        val image = JPEGFactory.createFromByteArray(doc, img.jpeg)
        val resources = PDResources()
        val imageName = resources.add(image)

        val form = doc.document.createCOSStream()
        form.setName(COSName.TYPE, "XObject")
        form.setName(COSName.SUBTYPE, "Form")
        form.setItem(COSName.BBOX, rect.cosArray)
        form.setItem(COSName.RESOURCES, resources.cosObject.also { it.isDirect = true })
        val content = "q ${n(ax)} ${n(ay)} ${n(bx)} ${n(by)} ${n(ox)} ${n(oy)} cm /$imageName Do Q"
        form.createOutputStream(COSName.FLATE_DECODE).use { it.write(content.toByteArray(Charsets.US_ASCII)) }

        val dict = COSDictionary()
        dict.setName(COSName.TYPE, "Annot")
        dict.setName(COSName.SUBTYPE, "Stamp")
        dict.setItem(COSName.RECT, rect.cosArray)
        dict.setInt(COSName.F, 4) // Print
        dict.setString(COSName.NM, NAME_PREFIX + UUID.randomUUID())
        dict.setString(COSName.T, AUTHOR)
        dict.setBoolean(MARKER, true)
        if (img.rotation != 0f) dict.setFloat(ROTATION, img.rotation)
        dict.setFloat(WIDTH, img.width)
        dict.setFloat(HEIGHT, img.height)
        dict.setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, form); isDirect = true })
        return PDAnnotation.createAnnotation(dict)
    }

    /** Compact number for content streams and rectangles: up to 4 decimals (needed for rotated axes). */
    private fun n(v: Float): String {
        val r = Math.round(v * 10000f) / 10000f
        return if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()
    }
}
