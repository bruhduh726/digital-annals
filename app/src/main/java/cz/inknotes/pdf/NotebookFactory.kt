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

    /** The shared background of a new notebook, marked with its style so it can be changed later. */
    internal fun background(doc: PDDocument, size: PDRectangle, style: Style, spacingMm: Float): PDFormXObject? {
        if (style == Style.BLANK) return null
        val form = PDFormXObject(doc)
        form.bBox = PDRectangle(size.width, size.height)
        markStyle(form.cosObject, style, spacingMm)
        form.cosObject.createOutputStream(COSName.FLATE_DECODE).use { it.write(backgroundContent(size.width, size.height, style, spacingMm)) }
        return form
    }

    fun markStyle(dict: COSDictionary, style: Style, spacingMm: Float) {
        dict.setName(STYLE_KEY, style.name)
        dict.setFloat(SPACING_KEY, spacingMm)
    }

    /** The background's drawing instructions (uncompressed) for a page of [width] x [height] points. */
    fun backgroundContent(width: Float, height: Float, style: Style, spacingMm: Float): ByteArray {
        val step = spacingMm * MM
        val sb = StringBuilder()
        when (style) {
            Style.DOTS -> {
                sb.append("0.66 G\n1 J\n").append(DOT_DIAMETER_PT).append(" w\n")
                var y = step / 2
                while (y < height) {
                    var x = step / 2
                    while (x < width) {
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
                var y = height - step
                while (y > step / 2) {
                    sb.append("0 ").append(fmt(y)).append(" m ").append(fmt(width)).append(' ').append(fmt(y)).append(" l\n")
                    y -= step
                }
                if (style == Style.GRID) {
                    var x = step
                    while (x < width) {
                        sb.append(fmt(x)).append(" 0 m ").append(fmt(x)).append(' ').append(fmt(height)).append(" l\n")
                        x += step
                    }
                }
                sb.append("S\n")
            }
            Style.BLANK -> Unit
        }
        return sb.toString().toByteArray(Charsets.US_ASCII)
    }

    /**
     * The style of an existing background: from its marks, or (notebooks made before they were
     * marked) recognised from the drawing instructions [content] as written by [backgroundContent].
     */
    fun styleOf(dict: COSDictionary, content: () -> String, height: Float): Pair<Style, Float>? {
        dict.getNameAsString(STYLE_KEY)?.let { name ->
            val style = Style.entries.firstOrNull { it.name == name } ?: return null
            return style to dict.getFloat(SPACING_KEY, 5f)
        }
        val text = content()
        val first = Regex("""(-?[0-9.]+) (-?[0-9.]+) m""").find(text)?.groupValues ?: return null
        return when {
            text.startsWith("0.66 G") -> Style.DOTS to round(2 * first[1].toFloat() / MM)
            text.startsWith("0.82 0.86 0.9 RG") -> {
                // Vertical grid lines start at the bottom edge: "x 0 m".
                val style = if (Regex("""(^|\n)[0-9.]+ 0 m """).containsMatchIn(text)) Style.GRID else Style.LINES
                style to round((height - first[2].toFloat()) / MM)
            }
            else -> null
        }
    }

    private fun round(mm: Float) = Math.round(mm * 10f) / 10f

    internal val STYLE_KEY: COSName = COSName.getPDFName("InkNotesStyle")
    internal val SPACING_KEY: COSName = COSName.getPDFName("InkNotesSpacing")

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

    /**
     * Restyles a notebook's pages with PdfBox (when [PdfAppend.setBackground] cannot): replaces the
     * shared background form's drawing, or gives a notebook created blank a form drawn first on
     * every page. Flags what changed for an incremental save.
     */
    fun setBackground(doc: PDDocument, style: NotebookFactory.Style, spacingMm: Float) {
        val first = doc.getPage(0)
        val existing = first.resources?.let { res -> res.xObjectNames.map { res.getXObject(it) }.filterIsInstance<PDFormXObject>().firstOrNull() }
        if (existing != null) {
            val box = first.mediaBox
            existing.cosObject.createOutputStream(COSName.FLATE_DECODE).use { it.write(NotebookFactory.backgroundContent(box.width, box.height, style, spacingMm)) }
            NotebookFactory.markStyle(existing.cosObject, style, spacingMm)
            existing.cosObject.isNeedToBeUpdated = true
            // An incremental save only reaches changed objects through flagged parents.
            for (page in doc.pages) {
                markChain(doc, page.cosObject)
                (page.cosObject.getItem(COSName.RESOURCES) as? com.tom_roush.pdfbox.cos.COSObject)?.let { (it.getObject() as? COSDictionary)?.isNeedToBeUpdated = true }
            }
            return
        }
        if (style == NotebookFactory.Style.BLANK) return
        val form = NotebookFactory.background(doc, first.mediaBox, style, spacingMm)!!
        for (page in doc.pages) {
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.PREPEND, true).use { it.drawForm(form) }
            markChain(doc, page.cosObject)
            (page.cosObject.getItem(COSName.RESOURCES) as? com.tom_roush.pdfbox.cos.COSObject)?.let { (it.getObject() as? COSDictionary)?.isNeedToBeUpdated = true }
        }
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
