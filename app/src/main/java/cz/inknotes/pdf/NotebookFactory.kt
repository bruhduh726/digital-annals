package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import java.io.File

/**
 * Handwritten notebooks are ordinary PDFs: blank pages with an optional dot grid drawn as vector
 * dots in the page content, so the grid also shows in other readers. All pages share one grid
 * Form XObject, so even long notebooks stay small.
 */
object NotebookFactory {

    const val MM = 72f / 25.4f
    val A4: PDRectangle = PDRectangle.A4

    data class Spec(val pages: Int = 1, val size: PDRectangle = A4, val dotSpacingMm: Float? = 5f)

    fun create(file: File, spec: Spec) {
        PDDocument().use { doc ->
            val grid = spec.dotSpacingMm?.let { dotGrid(doc, spec.size, it) }
            repeat(spec.pages) { addPage(doc, spec.size, grid) }
            doc.documentInformation.creator = "InkNotes"
            doc.save(file)
        }
    }

    /** Appends a blank page using the same grid as the first page, if it has one. */
    fun addPage(doc: PDDocument, size: PDRectangle, grid: PDFormXObject?): PDPage {
        val page = PDPage(size)
        doc.addPage(page)
        if (grid != null) PDPageContentStream(doc, page).use { cs -> cs.drawForm(grid) }
        return page
    }

    /** Grey round dots every [spacingMm], offset half a step from the page edges. */
    fun dotGrid(doc: PDDocument, size: PDRectangle, spacingMm: Float): PDFormXObject {
        val form = PDFormXObject(doc)
        form.bBox = PDRectangle(size.width, size.height)
        val step = spacingMm * MM
        val sb = StringBuilder()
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
        form.cosObject.createOutputStream(COSName.FLATE_DECODE).use { it.write(sb.toString().toByteArray(Charsets.US_ASCII)) }
        return form
    }

    private fun fmt(v: Float) = (Math.round(v * 100f) / 100f).toString()

    private const val DOT_DIAMETER_PT = 0.9f
}
