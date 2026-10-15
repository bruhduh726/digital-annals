package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup
import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PdfInkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun stroke(k: Int) = InkStroke(
        brush = InkBrush(InkBrush.PRESSURE_PEN, "#FF1E4FD8", 1.5f, 0.02f),
        x = listOf(50f + k, 80f + k, 120f + k),
        y = listOf(100f, 110f + k, 105f),
        t = listOf(0L, 8L, 16L),
        p = listOf(0.2f, 0.5f, 0.9f),
    )

    /** A thin quad around the centre line stands in for the real Ink outline. */
    private fun pageStroke(k: Int): PdfInk.PageStroke {
        val s = stroke(k)
        val outline = FloatArray(s.size * 4)
        for (i in 0 until s.size) {
            outline[2 * i] = s.x[i]; outline[2 * i + 1] = s.y[i] - 1
            val j = s.size * 2 - 1 - i
            outline[2 * j] = s.x[i]; outline[2 * j + 1] = s.y[i] + 1
        }
        return PdfInk.PageStroke(s, listOf(outline))
    }

    private fun notebook(pages: Int = 3): File =
        tmp.newFile("nb.pdf").also { NotebookFactory.create(it, NotebookFactory.Spec(pages = pages)) }

    private fun saveIncremental(src: File, edit: (PDDocument) -> Unit): File {
        val out = File(src.parentFile, "out-${System.nanoTime()}.pdf")
        PDDocument.load(src).use { doc ->
            edit(doc)
            out.outputStream().use { doc.saveIncremental(it) }
        }
        return out
    }

    @Test
    fun roundTripKeepsPressureAndOrder() {
        val strokes = (0 until 5).map(::pageStroke)
        val out = saveIncremental(notebook()) { PdfInk.writeNew(it, 1, strokes) }
        PDDocument.load(out).use { doc ->
            assertEquals(strokes.map { it.stroke }, PdfInk.read(doc, 1))
            assertEquals(emptyList<InkStroke>(), PdfInk.read(doc, 0))
        }
    }

    /** Regression: each new stroke used to reserve ~800 KB (two private scratch files). The test JVM has 256 MB. */
    @Test
    fun manyNewStrokesFitInMemory() {
        val strokes = (0 until 1000).map(::pageStroke)
        val out = saveIncremental(notebook()) { PdfInk.writeNew(it, 0, strokes) }
        PDDocument.load(out).use { doc -> assertEquals(1000, PdfInk.read(doc, 0).size) }
    }

    @Test
    fun annotationsAreStandardInkWithAppearance() {
        val out = saveIncremental(notebook()) { PdfInk.writeNew(it, 0, listOf(pageStroke(0))) }
        PDDocument.load(out).use { doc ->
            val page = doc.getPage(0)
            val a = page.annotations.single().cosObject
            assertEquals("Ink", a.getNameAsString(COSName.SUBTYPE))
            assertTrue(a.getDictionaryObject(COSName.getPDFName("InkList")) is COSArray)
            val ap = (a.getDictionaryObject(COSName.AP) as com.tom_roush.pdfbox.cos.COSDictionary).getDictionaryObject(COSName.N) as COSStream
            val content = ap.createInputStream().use { String(it.readBytes()) }
            assertTrue(content, content.contains(" rg") && content.trimEnd().endsWith("f"))
            // y is flipped: page units have the origin top-left, PDF bottom-left.
            val rect = a.getDictionaryObject(COSName.RECT) as COSArray
            val top = (rect.getObject(3) as com.tom_roush.pdfbox.cos.COSNumber).floatValue()
            assertEquals(page.cropBox.upperRightY - 100f + 1f + 1f, top, 0.01f)
        }
    }

    @Test
    fun unchangedStrokesAreKeptByNameSoIncrementsStaySmall() {
        val first = (0 until 30).map(::pageStroke)
        var names = emptyList<String>()
        val v1 = saveIncremental(notebook()) { names = PdfInk.writeNew(it, 0, first).names }
        val keep = names.map { n -> PdfInk.Item.Keep(n) { error("$n should be in the file") } }
        var w2: PdfInk.Written? = null
        val v2 = saveIncremental(v1) { w2 = PdfInk.write(it, 0, keep + PdfInk.Item.New(pageStroke(99))) }
        var w3: PdfInk.Written? = null
        val v3 = saveIncremental(v2) { doc -> w3 = PdfInk.write(doc, 0, w2!!.names.map { n -> PdfInk.Item.Keep(n) { error("missing") } }) }
        val oneStroke = v2.length() - v1.length()
        assertTrue("adding one stroke appended $oneStroke bytes", oneStroke < 3000)
        assertEquals(names, w2!!.names.take(30))
        assertFalse("rewriting the same strokes changes nothing", w3!!.changed)
        assertTrue("an empty increment is tiny", v3.length() - v2.length() < 300)
        PDDocument.load(v3).use { doc ->
            assertEquals(first.map { it.stroke } + pageStroke(99).stroke, PdfInk.read(doc, 0))
            assertEquals(w2!!.names, PdfInk.readStored(doc, 0).map { it.name })
        }
    }

    /** A stroke whose annotation is not in the file (e.g. a conflict copy of another version) is written from its data. */
    @Test
    fun missingKeptStrokeIsWrittenFromItsFallback() {
        var used = false
        val out = saveIncremental(notebook()) { doc ->
            PdfInk.write(doc, 0, listOf(PdfInk.Item.Keep("inknotes-not-there") { used = true; pageStroke(5) }))
        }
        assertTrue(used)
        PDDocument.load(out).use { assertEquals(listOf(pageStroke(5).stroke), PdfInk.read(it, 0)) }
    }

    @Test
    fun strokeWithoutOutlineIsStillStored() {
        val bare = PdfInk.PageStroke(stroke(3), emptyList())
        val out = saveIncremental(notebook()) { PdfInk.writeNew(it, 0, listOf(bare)) }
        PDDocument.load(out).use { assertEquals(listOf(bare.stroke), PdfInk.read(it, 0)) }
    }

    @Test
    fun inkListIsSimplifiedButKeepsEnds() {
        val xs = (0..100).map { it.toFloat() }
        val ys = xs.map { 0.01f * (it.toInt() % 2) } // jitter well below the tolerance
        val line = InkAnnotation.simplify(xs, ys, 0.05f)
        assertEquals(listOf(0f, 0f, 100f, 0f), line.toList())
        val corner = InkAnnotation.simplify(listOf(0f, 10f, 20f), listOf(0f, 10f, 0f), 0.05f)
        assertEquals(6, corner.size)
    }

    @Test
    fun otherAppsAnnotationsSurvive() {
        val withHighlight = saveIncremental(notebook()) { doc ->
            val page = doc.getPage(0)
            page.annotations = mutableListOf(PDAnnotationTextMarkup(PDAnnotationTextMarkup.SUB_TYPE_HIGHLIGHT))
            page.cosObject.isNeedToBeUpdated = true
            doc.documentCatalog.cosObject.isNeedToBeUpdated = true
            (doc.documentCatalog.pages.cosObject).isNeedToBeUpdated = true
        }
        val out = saveIncremental(withHighlight) { PdfInk.writeNew(it, 0, listOf(pageStroke(1))) }
        val out2 = saveIncremental(out) { PdfInk.writeNew(it, 0, emptyList()) }
        PDDocument.load(out2).use { doc ->
            val subtypes = doc.getPage(0).annotations.map { it.subtype }
            assertEquals(listOf("Highlight"), subtypes)
        }
    }

    @Test
    fun notebookHasPagesAndSharedGrid() {
        val f = notebook(pages = 50)
        assertTrue("50-page notebook is ${f.length()} bytes", f.length() < 60_000)
        PDDocument.load(f).use { doc ->
            assertEquals(50, doc.numberOfPages)
            val grid = doc.getPage(0).resources.xObjectNames.single()
            assertEquals(grid, doc.getPage(49).resources.xObjectNames.single())
        }
    }
}
