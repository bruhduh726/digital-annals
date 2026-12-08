package cz.inknotes.pdf

import com.tom_roush.pdfbox.io.RandomAccessBuffer
import com.tom_roush.pdfbox.pdfparser.PDFParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup
import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PdfAppendTest {

    private fun stroke(k: Int, color: String = "#FF000000") = InkStroke(
        brush = InkBrush(InkBrush.PRESSURE_PEN, color, 1.2f, 0.02f),
        x = (0 until 20).map { 40f + k + it * 3f }, y = (0 until 20).map { 60f + k * 2 + (it % 3) * 0.7f },
        t = (0 until 20).map { it * 8L }, p = (0 until 20).map { 0.3f + it * 0.01f },
    )

    private fun pageStroke(k: Int, color: String = "#FF000000"): PdfInk.PageStroke {
        val s = stroke(k, color)
        val outline = FloatArray(s.size * 4)
        for (i in 0 until s.size) {
            outline[2 * i] = s.x[i]; outline[2 * i + 1] = s.y[i] - 0.6f
            val j = s.size * 2 - 1 - i
            outline[2 * j] = s.x[i]; outline[2 * j + 1] = s.y[i] + 0.6f
        }
        return PdfInk.PageStroke(s, listOf(outline))
    }

    /** Strict parsing verifies every cross-reference offset (it fails instead of repairing). */
    private fun strictlyValid(bytes: ByteArray) {
        val parser = PDFParser(RandomAccessBuffer(bytes))
        parser.isLenient = false
        parser.parse()
        parser.pdDocument.close()
    }

    /** A PdfBox save, as the session does it, returning the new bytes and structure. */
    private fun pdfBoxSave(bytes: ByteArray, edit: (PDDocument) -> Unit): Pair<ByteArray, PdfStructure> =
        PDDocument.load(bytes).use { doc ->
            edit(doc)
            val out = ByteArrayOutputStream()
            val saved = PdfSave.incremental(doc, RandomAccessBuffer(bytes), bytes.size.toLong(), out)
            out.toByteArray() to PdfStructure.afterSave(doc, saved)!!
        }

    private fun append(bytes: ByteArray, st: PdfStructure, vararg updates: PdfAppend.PageUpdate): Triple<ByteArray, PdfStructure, PdfAppend.Appended> {
        val out = ByteArrayOutputStream()
        out.write(bytes)
        val a = PdfAppend.append(st, updates.toList(), out)
        val result = out.toByteArray()
        assertEquals(result.size.toLong(), a.length)
        return Triple(result, st.after(a), a)
    }

    private fun keep(names: List<String>) = names.map { n -> PdfInk.Item.Keep(n) { error("$n must be in the file") } }

    @Test
    fun appendedUpdatesAreValidAndReadBack() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 3))
        // First save of a page goes through PdfBox and makes its annotation list an object.
        var names0 = emptyList<String>()
        val (v1, st1) = pdfBoxSave(nb) { names0 = PdfInk.writeNew(it, 0, listOf(pageStroke(0), pageStroke(1))).names }
        assertTrue(st1.canAppendTo(0))
        strictlyValid(v1)

        // Append: keep both, add one.
        val (v2, st2, a2) = append(v1, st1, PdfAppend.PageUpdate(0, keep(names0) + PdfInk.Item.New(pageStroke(2, "#FF1E4FD8"))))
        strictlyValid(v2)
        // Append again on top: erase the first stroke, add another.
        val names2 = a2.names.single()
        val (v3, st3, _) = append(v2, st2, PdfAppend.PageUpdate(0, keep(names2.drop(1)) + PdfInk.Item.New(pageStroke(3))))
        strictlyValid(v3)

        PDDocument.load(v3).use { doc ->
            assertEquals(listOf(stroke(1), stroke(2, "#FF1E4FD8"), stroke(3)), PdfInk.read(doc, 0))
            assertEquals(3, doc.numberOfPages)
            assertTrue(PdfInk.read(doc, 1).isEmpty())
            // A rescan of the written file agrees with the structure kept in memory.
            val scanned = PdfStructure.scan(doc, v3.size.toLong())!!
            assertEquals(st3.pages[0].annots, scanned.pages[0].annots)
            assertEquals(st3.pages[0].annotsRef, scanned.pages[0].annotsRef)
            assertEquals(st3.nextNumber, scanned.nextNumber)
        }
        // PdfBox can save on top of an appended file (e.g. adding a page later).
        val (v4, _) = pdfBoxSave(v3) { NotebookPages.insertAfter(it, 0) }
        strictlyValid(v4)
        PDDocument.load(v4).use { assertEquals(4, it.numberOfPages); assertEquals(3, PdfInk.read(it, 0).size) }
    }

    @Test
    fun anAppendedStrokeCostsLittle() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 1))
        var names = emptyList<String>()
        val (v1, st1) = pdfBoxSave(nb) { names = PdfInk.writeNew(it, 0, (0 until 50).map(::pageStroke)).names }
        val (v2, _, _) = append(v1, st1, PdfAppend.PageUpdate(0, keep(names) + PdfInk.Item.New(pageStroke(99))))
        val cost = v2.size - v1.size
        // One stroke (~20 points) plus the page's list of 51 references and a small xref.
        assertTrue("appending one stroke cost $cost bytes", cost < 2_500)
    }

    @Test
    fun newPagesAcceptAppendsRightAway() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 1))
        val (v1, st1) = pdfBoxSave(nb) { NotebookPages.insertAfter(it, 0) }
        assertTrue(st1.canAppendTo(1))
        val (v2, _, _) = append(v1, st1, PdfAppend.PageUpdate(1, listOf(PdfInk.Item.New(pageStroke(5)))))
        strictlyValid(v2)
        PDDocument.load(v2).use { assertEquals(listOf(stroke(5)), PdfInk.read(it, 1)) }
    }

    @Test
    fun otherAppsAnnotationsSurviveAppends() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 1))
        val (v1, _) = pdfBoxSave(nb) { doc ->
            val page = doc.getPage(0)
            page.annotations = mutableListOf(PDAnnotationTextMarkup(PDAnnotationTextMarkup.SUB_TYPE_HIGHLIGHT))
            page.cosObject.isNeedToBeUpdated = true
            doc.documentCatalog.cosObject.isNeedToBeUpdated = true
            doc.documentCatalog.pages.cosObject.isNeedToBeUpdated = true
        }
        var names = emptyList<String>()
        val (v2, st2) = pdfBoxSave(v1) { names = PdfInk.writeNew(it, 0, listOf(pageStroke(1))).names }
        val (v3, _, _) = append(v2, st2, PdfAppend.PageUpdate(0, emptyList())) // erase ours
        strictlyValid(v3)
        PDDocument.load(v3).use { doc -> assertEquals(listOf("Highlight"), doc.getPage(0).annotations.map { it.subtype }) }
        assertNotNull(names.single())
    }

    @Test
    fun keptStrokeMissingFromTheFileIsWrittenFromItsData() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 1))
        val (v1, st1) = pdfBoxSave(nb) { PdfInk.writeNew(it, 0, emptyList()) ; NotebookPages.insertAfter(it, 0) }
        val (v2, _, _) = append(v1, st1, PdfAppend.PageUpdate(1, listOf(PdfInk.Item.Keep("inknotes-gone") { pageStroke(7) })))
        PDDocument.load(v2).use { assertEquals(listOf(stroke(7)), PdfInk.read(it, 1)) }
    }

    @Test
    fun numbersArePlainDecimals() {
        assertEquals("0.0001", InkAnnotation.num(0.0001f))
        assertEquals("12", InkAnnotation.num(12f))
        assertEquals("-3.5", InkAnnotation.num(-3.5f))
        assertEquals("841.89", InkAnnotation.num(841.89f))
    }

    private fun insert(bytes: ByteArray, st: PdfStructure, after: Int): Pair<ByteArray, PdfStructure> {
        val out = ByteArrayOutputStream()
        out.write(bytes)
        val next = PdfAppend.insertPage(st, after, out)
        val result = out.toByteArray()
        assertEquals(result.size.toLong(), next.length)
        return result to next
    }

    @Test
    fun pagesInsertedDirectlyShareTheBackgroundAndTakeStrokes() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 2))
        val st0 = PDDocument.load(nb).use { PdfStructure.scan(it, nb.size.toLong())!! }
        assertTrue(st0.canInsertPages)
        // In the middle and at the end, one after another without parsing.
        val (v1, st1) = insert(nb, st0, 0)
        strictlyValid(v1)
        val (v2, st2) = insert(v1, st1, 2)
        strictlyValid(v2)
        assertTrue(st2.canAppendTo(1) && st2.canAppendTo(3))
        val (v3, _, a3) = append(v2, st2, PdfAppend.PageUpdate(1, listOf(PdfInk.Item.New(pageStroke(0)))), PdfAppend.PageUpdate(3, listOf(PdfInk.Item.New(pageStroke(1)))))
        strictlyValid(v3)
        assertEquals(2, a3.names.size)
        PDDocument.load(v3).use { doc ->
            assertEquals(4, doc.numberOfPages)
            val background = doc.getPage(0).contentStreams.next().cosObject
            // Inserted pages reuse the first page's background stream (as NotebookPages.insertAfter).
            for (i in listOf(1, 3)) {
                assertTrue("page $i shares the background", doc.getPage(i).contentStreams.next().cosObject === background)
                assertEquals(doc.getPage(0).mediaBox.height, doc.getPage(i).mediaBox.height, 0.001f)
            }
            assertEquals(listOf(stroke(0)), PdfInk.read(doc, 1))
            assertEquals(listOf(stroke(1)), PdfInk.read(doc, 3))
            assertTrue(PdfInk.read(doc, 0).isEmpty() && PdfInk.read(doc, 2).isEmpty())
        }
        // A PdfBox save afterwards still sees a consistent page tree.
        val (v4, st4) = pdfBoxSave(v3) { NotebookPages.insertAfter(it, 3) }
        strictlyValid(v4)
        assertTrue(st4.canInsertPages)
        PDDocument.load(v4).use { assertEquals(5, it.numberOfPages) }
    }

    @Test
    fun otherPdfsGetBlankInsertedPages() {
        val plain = PDDocument().use { doc ->
            doc.addPage(com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle.LETTER))
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
        val st = PDDocument.load(plain).use { PdfStructure.scan(it, plain.size.toLong())!! }
        val (v1, _) = insert(plain, st, 0)
        strictlyValid(v1)
        PDDocument.load(v1).use { doc ->
            assertEquals(2, doc.numberOfPages)
            assertEquals(792f, doc.getPage(1).mediaBox.height, 0.001f)
            assertTrue(!doc.getPage(1).hasContents())
        }
    }

    private fun setBackground(bytes: ByteArray, st: PdfStructure, style: NotebookFactory.Style, mm: Float): Pair<ByteArray, PdfStructure> {
        val out = ByteArrayOutputStream()
        out.write(bytes)
        val next = PdfAppend.setBackground(st, style, mm, out)
        val result = out.toByteArray()
        assertEquals(result.size.toLong(), next.length)
        return result to next
    }

    private fun scan(bytes: ByteArray) = PDDocument.load(bytes).use { PdfStructure.scan(it, bytes.size.toLong())!! }

    @Test
    fun backgroundIsRestyledInPlaceForAllPages() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 2, style = NotebookFactory.Style.DOTS, spacingMm = 5f))
        val st0 = scan(nb)
        assertEquals(NotebookFactory.Style.DOTS, st0.background!!.style)
        assertEquals(5f, st0.background!!.spacingMm, 0.01f)
        // Insert a page, restyle, then strokes still append and the new style is read back.
        val (v1, st1) = insert(nb, st0, 1)
        val (v2, st2) = setBackground(v1, st1, NotebookFactory.Style.GRID, 7f)
        strictlyValid(v2)
        assertEquals(NotebookFactory.Style.GRID, st2.background!!.style)
        val (v3, _, _) = append(v2, st2, PdfAppend.PageUpdate(2, listOf(PdfInk.Item.New(pageStroke(0)))))
        strictlyValid(v3)
        val st3 = scan(v3)
        assertEquals(NotebookFactory.Style.GRID, st3.background!!.style)
        assertEquals(7f, st3.background!!.spacingMm, 0.01f)
        PDDocument.load(v3).use { doc ->
            assertEquals(3, doc.numberOfPages)
            assertEquals(listOf(stroke(0)), PdfInk.read(doc, 2))
            val form = doc.getPage(2).resources.let { r -> r.getXObject(r.xObjectNames.first()) } as com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
            val text = String(form.cosObject.createInputStream().readBytes(), Charsets.ISO_8859_1)
            assertTrue(text, text.startsWith("0.82 0.86 0.9 RG"))
        }
    }

    @Test
    fun unmarkedBackgroundsAreRecognised() {
        for ((style, mm) in listOf(NotebookFactory.Style.DOTS to 3f, NotebookFactory.Style.LINES to 7f, NotebookFactory.Style.GRID to 10f)) {
            val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 1, style = style, spacingMm = mm))
            // As notebooks made before the marks: remove them.
            val old = PDDocument.load(nb).use { doc ->
                val res = doc.getPage(0).resources
                val form = res.getXObject(res.xObjectNames.first()) as com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
                form.cosObject.removeItem(NotebookFactory.STYLE_KEY)
                form.cosObject.removeItem(NotebookFactory.SPACING_KEY)
                ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
            }
            val bg = scan(old).background!!
            assertEquals(style, bg.style)
            assertEquals(mm, bg.spacingMm, 0.01f)
        }
    }

    @Test
    fun blankNotebooksGetABackgroundThroughPdfBox() {
        val nb = NotebookFactory.create(NotebookFactory.Spec(pages = 2, style = NotebookFactory.Style.BLANK))
        assertEquals(NotebookFactory.Style.BLANK, scan(nb).background!!.style)
        assertTrue(scan(nb).background!!.ref == null)
        val (v1, st1) = pdfBoxSave(nb) { NotebookPages.setBackground(it, NotebookFactory.Style.LINES, 5f) }
        strictlyValid(v1)
        assertEquals(NotebookFactory.Style.LINES, st1.background!!.style)
        // From now on the quick way works, and new pages share the background.
        val (v2, st2) = setBackground(v1, st1, NotebookFactory.Style.DOTS, 3f)
        val (v3, _) = insert(v2, st2, 1)
        strictlyValid(v3)
        PDDocument.load(v3).use { doc ->
            assertEquals(3, doc.numberOfPages)
            for (i in 0 until 3) assertTrue("page $i draws the background", doc.getPage(i).resources.xObjectNames.count() == 1)
        }
        assertEquals(NotebookFactory.Style.DOTS, scan(v3).background!!.style)
    }
}
