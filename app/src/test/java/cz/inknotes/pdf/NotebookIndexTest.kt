package cz.inknotes.pdf

import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotebookIndexTest {

    /** Canvas strokes are just objects with a page here. */
    private class S(val page: Int)

    private var conversions = 0
    private fun convert(s: S, page: Int): PdfInk.PageStroke {
        conversions++
        val st = InkStroke(InkBrush(InkBrush.PRESSURE_PEN, "#FF000000", 1f, 0.01f), listOf(page.toFloat()), listOf(0f), listOf(0L))
        return PdfInk.PageStroke(st, emptyList())
    }

    private fun index(vararg pages: Pair<Int, List<Pair<S, String?>>>) = NotebookIndex<S>().apply { reset(pages.toMap()) }

    private fun NotebookIndex<S>.plan(strokes: List<S>, all: Boolean = false) = plan(strokes, { it.page }, ::convert, all)

    @Test
    fun unchangedDocumentNeedsNoWrite() {
        val a = S(0); val b = S(1)
        val idx = index(0 to listOf(a to "n-a"), 1 to listOf(b to "n-b"))
        assertTrue(idx.plan(listOf(a, b)).isEmpty())
        assertEquals(0, conversions)
    }

    @Test
    fun onlyTheChangedPageIsWrittenAndOnlyNewStrokesConverted() {
        val a = S(0); val b = S(1); val c = S(1)
        val idx = index(0 to listOf(a to "n-a"), 1 to listOf(b to "n-b"))
        val plans = idx.plan(listOf(a, b, c))
        assertEquals(listOf(1), plans.map { it.page })
        val items = plans.single().items
        assertEquals("n-b", (items[0] as PdfInk.Item.Keep).name)
        assertTrue(items[1] is PdfInk.Item.New)
        assertEquals(1, conversions) // only c
        idx.commit(plans, listOf(listOf("n-b", "n-c")), listOf(a, b, c))
        assertEquals("n-c", idx.nameOf(c))
        assertTrue(idx.plan(listOf(a, b, c)).isEmpty())
    }

    @Test
    fun erasingTheLastStrokeOfAPageRewritesItEmpty() {
        val a = S(0); val b = S(1)
        val idx = index(0 to listOf(a to "n-a"), 1 to listOf(b to "n-b"))
        val plans = idx.plan(listOf(a))
        assertEquals(1, plans.single().page)
        assertTrue(plans.single().items.isEmpty())
        idx.commit(plans, listOf(emptyList()), listOf(a))
        assertTrue(idx.plan(listOf(a)).isEmpty())
    }

    @Test
    fun reorderingIsAChange() {
        val a = S(0); val b = S(0)
        val idx = index(0 to listOf(a to "n-a", b to "n-b"))
        assertEquals(1, idx.plan(listOf(b, a)).size)
    }

    @Test
    fun strokesStoredWithoutNameAreRewritten() {
        val a = S(0)
        val idx = index(0 to listOf(a to null))
        assertTrue(idx.plan(listOf(a)).single().items.single() is PdfInk.Item.New)
        assertEquals(listOf(a), idx.unsaved(listOf(a)))
    }

    @Test
    fun conflictCopyWritesEveryPageButConvertsLazily() {
        val a = S(0); val b = S(1)
        val idx = index(0 to listOf(a to "n-a"), 1 to listOf(b to "n-b"))
        val plans = idx.plan(listOf(a, b), all = true)
        assertEquals(listOf(0, 1), plans.map { it.page })
        assertEquals(0, conversions) // kept strokes convert only if their annotation is missing
    }
}
