package cz.inknotes.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LassoTest {

    private fun square() = Lasso().apply {
        add(0f, 0f); add(10f, 0f); add(10f, 10f); add(0f, 10f)
    }

    @Test
    fun pointInsideAndOutside() {
        val l = square()
        assertTrue(l.contains(5f, 5f))
        assertFalse(l.contains(15f, 5f))
        assertFalse(l.contains(-1f, 5f))
    }

    @Test
    fun concavePolygon() {
        // U shape: the notch between x=4..6 above y=4 is outside.
        val l = Lasso().apply {
            add(0f, 0f); add(10f, 0f); add(10f, 10f); add(6f, 10f)
            add(6f, 4f); add(4f, 4f); add(4f, 10f); add(0f, 10f)
        }
        assertTrue(l.contains(2f, 8f))
        assertFalse(l.contains(5f, 8f))
        assertTrue(l.contains(5f, 2f))
    }

    @Test
    fun tooFewPointsSelectsNothing() {
        val l = Lasso().apply { add(0f, 0f); add(10f, 10f) }
        assertFalse(l.contains(5f, 5f))
    }

    @Test
    fun fractionThreshold() {
        val l = square()
        val pts = listOf(1f to 1f, 2f to 2f, 3f to 3f, 20f to 20f, 30f to 30f) // 3 of 5 inside
        val sel = { f: Float -> l.selects(pts.size, f) { i, out -> out[0] = pts[i].first; out[1] = pts[i].second } }
        assertTrue(sel(0.6f))
        assertFalse(sel(0.8f))
    }
}
