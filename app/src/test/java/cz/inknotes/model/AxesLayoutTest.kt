package cz.inknotes.model

import org.junit.Assert.assertEquals
import org.junit.Test

class AxesLayoutTest {

    private fun assertNear(expected: Float, actual: Float) = assertEquals(expected, actual, 1e-3f)

    @Test
    fun `a new plot has its origin bottom-left and whole cells`() {
        val a = AxesLayout.create(100f, 200f, 152f, 140f, 10f)
        assertNear(100f, a.ox); assertNear(200f, a.oy)
        assertNear(150f, a.right); assertNear(140f, a.top)
        assertEquals(listOf(100f, 110f, 120f, 130f, 140f, 150f), a.gridXs())
        assertEquals(listOf(140f, 150f, 160f, 170f, 180f, 190f, 200f), a.gridYs())
    }

    @Test
    fun `enlarging the frame adds grid lines at the same step`() {
        val a = AxesLayout.create(0f, 100f, 50f, 50f, 10f)
        // Drag the top-right corner out, the bottom-left one stays.
        val b = a.withFrame(a.left, a.bottom, 93f, 28f)
        assertNear(90f, b.right); assertNear(30f, b.top)
        assertEquals(10, b.gridXs().size)
        b.gridXs().zipWithNext().forEach { (u, v) -> assertNear(10f, v - u) }
    }

    @Test
    fun `the frame keeps at least one cell and contains the origin`() {
        val a = AxesLayout(0f, 0f, 100f, 100f, 50f, 50f, 10f)
        val tiny = a.withFrame(0f, 100f, 1f, 99f)
        assertNear(10f, tiny.right); assertNear(90f, tiny.top)
        assertNear(10f, tiny.ox); assertNear(90f, tiny.oy)
    }

    @Test
    fun `the origin snaps to grid intersections inside the frame`() {
        val a = AxesLayout(0f, 0f, 100f, 100f, 0f, 100f, 10f)
        val b = a.withOrigin(43f, 57f)
        assertNear(40f, b.ox); assertNear(60f, b.oy)
        val c = a.withOrigin(250f, -30f)
        assertNear(100f, c.ox); assertNear(0f, c.oy)
        // The grid itself does not move.
        assertEquals(a.gridXs(), b.gridXs())
    }
}
