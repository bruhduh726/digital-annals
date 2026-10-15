package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Handwritten notebooks are ordinary PDFs: pages with an optional dot, line or square grid drawn
 * as vectors in the page content (so it also shows in other readers). All pages share one
 * background Form XObject, so even long notebooks stay small.
 */
object NotebookFactory {

    const val MM = 72f / 25.4f
    const val CREATOR = "InkNotes"
    val A4: PDRectangle = PDRectangle.A4

    enum class Style { DOTS, LINES, GRID, BLANK }

    data class Spec(
        val pages: Int = 1,
        val size: PDRectangle = A4,
        val style: Style = Style.DOTS,
        val spacingMm: Float = 5f,
    )

    fun create(spec: Spec): ByteArray {
        PDDocument().use { doc ->
            val grid = background(doc, spec.size, spec.style, spec.spacingMm)
            repeat(spec.pages) {
                val page = PDPage(spec.size)
                doc.addPage(page)
                if (grid != null) PDPageContentStream(doc, page).use { cs -> cs.drawForm(grid) }
            }
            doc.documentInformation.creator = CREATOR
            return ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
    }

    fun create(file: File, spec: Spec) = file.writeBytes(create(spec))

    /** True for notebooks made by InkNotes (their pages share one background). */
    fun isNotebook(doc: PDDocument): Boolean = doc.documentInformation.creator == CREATOR

    private fun background(doc: PDDocument, size: PDRectangle, style: Style, spacingMm: Float): PDFormXObject? {
        if (style == Style.BLANK) return null
        val form = PDFormXObject(doc)
        form.bBox = PDRectangle(size.width, size.height)
        val step = spacingMm * MM
        val sb = StringBuilder()
        when (style) {
            Style.DOTS -> {
                sb.append("0.66 G\n1 J\n").append(DOT_DIAMETER_PT).append(" w\n")
                var y = step / 2
                while (y < size.height) {
                    var x = step / 2
                    while (x < size.width) {
                        val xs = fmt(x); val ys = fmt(y)
                        // A zero-length line with round caps is a dot.
                        sb.append(xs).append(' ').append(ys).append(" m ").append(xs).append(' ').append(ys).append(" l\n")
                        x += step
                    }
                    y += step
                }
                sb.append("S\n")
            }
            Style.LINES, Style.GRID -> {
                sb.append("0.82 0.86 0.9 RG\n").append(LINE_WIDTH_PT).append(" w\n")
                // Lines from the top so the first line sits one step below the top edge.
                var y = size.height - step
                while (y > step / 2) {
                    sb.append("0 ").append(fmt(y)).append(" m ").append(fmt(size.width)).append(' ').append(fmt(y)).append(" l\n")
                    y -= step
                }
                if (style == Style.GRID) {
                    var x = step
                    while (x < size.width) {
                        sb.append(fmt(x)).append(" 0 m ").append(fmt(x)).append(' ').append(fmt(size.height)).append(" l\n")
                        x += step
                    }
                }
                sb.append("S\n")
            }
            Style.BLANK -> Unit
        }
        form.cosObject.createOutputStream(COSName.FLATE_DECODE).use { it.write(sb.toString().toByteArray(Charsets.US_ASCII)) }
        return form
    }

    private fun fmt(v: Float) = (Math.round(v * 100f) / 100f).toString()

    private const val DOT_DIAMETER_PT = 0.9f
    private const val LINE_WIDTH_PT = 0.4f
}

/** Page operations saved as incremental updates (see [PdfInk] for why flags are needed). */
object NotebookPages {

    /**
     * Inserts a page after [index] with the same size. In InkNotes notebooks it shares the
     * background of the first page; in other PDFs it is blank.
     */
    fun insertAfter(doc: PDDocument, index: Int): PDPage {
        val ref = doc.getPage(index)
        val page = PDPage(ref.mediaBox)
        if (NotebookFactory.isNotebook(doc)) {
            val template = doc.getPage(0).cosObject
            // Only the background: the notebook writes it as the first content stream, and anything
            // added to the first page later (e.g. content appended by another tool) must not be copied.
            when (val contents = template.getItem(COSName.CONTENTS)) {
                is COSArray -> if (contents.size() > 0) page.cosObject.setItem(COSName.CONTENTS, contents.get(0))
                null -> {}
                else -> page.cosObject.setItem(COSName.CONTENTS, contents)
            }
            template.getItem(COSName.RESOURCES)?.let { page.cosObject.setItem(COSName.RESOURCES, it) }
        }
        // An empty annotation list as its own object, so the first stroke can be appended (PdfAppend).
        page.cosObject.setItem(COSName.ANNOTS, com.tom_roush.pdfbox.cos.COSObject(COSArray()))
        doc.pages.insertAfter(page, ref)
        markChain(doc, page.cosObject)
        return page
    }

    fun delete(doc: PDDocument, index: Int) {
        val parent = doc.getPage(index).cosObject.getDictionaryObject(COSName.PARENT) as? COSDictionary
        doc.removePage(index)
        parent?.let { markChain(doc, it) }
    }

    /** Flags [node] and its ancestors in the page tree plus the catalog for an incremental save. */
    private fun markChain(doc: PDDocument, node: COSDictionary) {
        doc.documentCatalog.cosObject.isNeedToBeUpdated = true
        var n: COSDictionary? = node
        while (n != null) {
            n.isNeedToBeUpdated = true
            n = n.getDictionaryObject(COSName.PARENT) as? COSDictionary
        }
    }
}
