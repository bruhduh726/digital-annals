package cz.inknotes.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class NotebookTest {

    /** Saved like the app saves notebooks. */
    private fun incremental(bytes: ByteArray, edit: (PDDocument) -> Unit): ByteArray =
        PDDocument.load(bytes).use { doc ->
            edit(doc)
            PdfSave.incremental(doc, bytes)
        }

    @Test
    fun layoutStacksPagesWithGaps() {
        val l = PageLayout(listOf(100f to 200f, 100f to 200f, 100f to 300f), gap = 10f)
        assertEquals(listOf(0f, 210f, 420f), l.slots.map { it.top })
        assertEquals(720f, l.totalHeight)
        assertEquals(0, l.pageAt(-50f))
        assertEquals(0, l.pageAt(204f)) // in the gap, nearer page 1
        assertEquals(1, l.pageAt(206f))
        assertEquals(2, l.pageAt(9999f))
        assertEquals(listOf(1, 2), l.visible(300f, 500f).map { it.index })
    }

    @Test
    fun shiftMovesOnlyY() {
        val l = PageLayout(listOf(100f to 100f))
        val s = InkStroke(InkBrush(InkBrush.PRESSURE_PEN, "#FF000000", 1f, 0.01f), listOf(1f), listOf(2f), listOf(0L))
        assertEquals(listOf(-8f), l.shift(s, -10f).y)
        assertEquals(listOf(1f, 12f, 3f, 14f), l.shift(floatArrayOf(1f, 2f, 3f, 4f), 10f).toList())
    }

    @Test
    fun templatesCreateSmallSharedBackgrounds() {
        for (style in NotebookFactory.Style.entries) {
            val bytes = NotebookFactory.create(NotebookFactory.Spec(pages = 20, style = style))
            PDDocument.load(bytes).use { doc ->
                assertEquals(20, doc.numberOfPages)
                assertTrue(NotebookFactory.isNotebook(doc))
                val forms = doc.getPage(0).resources?.xObjectNames?.toList().orEmpty()
                assertEquals(if (style == NotebookFactory.Style.BLANK) 0 else 1, forms.size)
            }
            assertTrue("$style: ${bytes.size} bytes", bytes.size < 30_000)
        }
    }

    @Test
    fun insertPageIncrementallySharesBackground() {
        val v1 = NotebookFactory.create(NotebookFactory.Spec(pages = 3))
        val v2 = incremental(v1) { NotebookPages.insertAfter(it, 0) }
        assertTrue("increment ${v2.size - v1.size} bytes", v2.size - v1.size < 2_000)
        PDDocument.load(v2).use { doc ->
            assertEquals(4, doc.numberOfPages)
            val first = doc.getPage(0).cosObject.getDictionaryObject(COSName.CONTENTS)
            assertSame(first, doc.getPage(1).cosObject.getDictionaryObject(COSName.CONTENTS))
        }
    }

    /** Regression: content appended to page 1 (after the background) was copied onto new pages. */
    @Test
    fun newPageGetsOnlyTheBackgroundOfPageOne() {
        val v1 = NotebookFactory.create(NotebookFactory.Spec(pages = 1))
        val v2 = PDDocument.load(v1).use { doc ->
            PDPageContentStream(doc, doc.getPage(0), PDPageContentStream.AppendMode.APPEND, true).use { it.addRect(10f, 10f, 50f, 50f); it.fill() }
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
        val v3 = incremental(v2) { NotebookPages.insertAfter(it, 0) }
        PDDocument.load(v3).use { doc ->
            val first = doc.getPage(0).cosObject.getDictionaryObject(COSName.CONTENTS) as COSArray
            assertEquals(2, first.size())
            assertSame(first.getObject(0), doc.getPage(1).cosObject.getDictionaryObject(COSName.CONTENTS))
        }
    }

    @Test
    fun deletePageIncrementallyKeepsOthersAndTheirInk() {
        val stroke = InkStroke(InkBrush(InkBrush.PRESSURE_PEN, "#FF000000", 1f, 0.01f), listOf(10f, 20f), listOf(10f, 20f), listOf(0L, 8L))
        val outline = floatArrayOf(10f, 9f, 20f, 19f, 20f, 21f, 10f, 11f)
        val v1 = NotebookFactory.create(NotebookFactory.Spec(pages = 3))
        val v2 = incremental(v1) { PdfInk.writeNew(it, 2, listOf(PdfInk.PageStroke(stroke, listOf(outline)))) }
        val v3 = incremental(v2) { NotebookPages.delete(it, 1) }
        PDDocument.load(v3).use { doc ->
            assertEquals(2, doc.numberOfPages)
            assertEquals(listOf(stroke), PdfInk.read(doc, 1)) // former page 3
        }
    }

    /** The last trailer's /Size must cover every object number in the file (readers rely on it). */
    @Test
    fun deletingAPageKeepsTheTrailerSizeValid() {
        val v1 = NotebookFactory.create(NotebookFactory.Spec(pages = 3))
        val v2 = incremental(v1) { NotebookPages.insertAfter(it, 0) }
        val v3 = incremental(v2) { NotebookPages.delete(it, 1) }
        val text = String(v3, Charsets.ISO_8859_1)
        val highest = Regex("""(\d+) 0 obj""").findAll(text).maxOf { it.groupValues[1].toInt() }
        val size = Regex("""/Size (\d+)""").findAll(text).last().groupValues[1].toInt()
        assertTrue("last /Size $size, highest object $highest", size > highest)
    }
}
