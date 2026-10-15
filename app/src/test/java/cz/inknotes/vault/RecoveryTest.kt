package cz.inknotes.vault

import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun stroke(x: Float, color: String = "#ff000000") = InkStroke(
        InkBrush(InkBrush.PRESSURE_PEN, color, 2f, 0.1f),
        x = listOf(x, x + 5f), y = listOf(10f, 12f), t = listOf(0L, 8L), p = listOf(0.5f, 0.6f),
    )

    @Test
    fun copiesAreKeptPerDocumentAndReplaced() {
        val r = Recovery(tmp.newFolder("rec"))
        assertNull(r.find("a.pdf"))
        r.write(Recovery.Copy("a.pdf", 1L, listOf(Recovery.PageStroke(0, stroke(1f)))))
        r.write(Recovery.Copy("b.pdf", 2L, emptyList()))
        r.write(Recovery.Copy("a.pdf", 3L, listOf(Recovery.PageStroke(1, stroke(1f)), Recovery.PageStroke(1, stroke(2f)))))
        val a = r.find("a.pdf")!!
        assertEquals(3L, a.savedAt)
        assertEquals(stroke(2f), a.strokes[1].stroke)
        assertEquals(2L, r.find("b.pdf")!!.savedAt)
        r.delete("a.pdf")
        assertNull(r.find("a.pdf"))
    }

    @Test
    fun missingSkipsStrokesAlreadyThereIncludingFloatNoise() {
        val saved = Recovery.PageStroke(0, stroke(1f))
        val savedAgain = Recovery.PageStroke(0, stroke(1.0001f)) // same stroke after a file round trip
        val lost = Recovery.PageStroke(0, stroke(50f))
        val otherPage = Recovery.PageStroke(1, stroke(1f))
        val otherColor = Recovery.PageStroke(0, stroke(1f, "#ff1e4fd8"))
        val rescued = listOf(saved, lost, otherPage, otherColor)
        assertEquals(listOf(lost, otherPage, otherColor), Recovery.missing(rescued, listOf(savedAgain).map(Recovery::key)))
    }

    @Test
    fun duplicatesAreMatchedOneToOne() {
        val s = Recovery.PageStroke(0, stroke(1f))
        assertEquals(listOf(s), Recovery.missing(listOf(s, s), listOf(Recovery.key(s))))
    }
}
