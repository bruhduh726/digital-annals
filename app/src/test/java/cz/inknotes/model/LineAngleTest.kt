package cz.inknotes.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LineAngleTest {
    private val eps = 1e-3f

    @Test
    fun screenYDownIsCounterclockwise() {
        // Up and to the right on screen (y decreases) is 45° counterclockwise.
        assertEquals(45f, LineAngle.measure(0f, 0f, 10f, -10f).degrees, eps)
        // Down and to the right is 135° as an undirected line.
        assertEquals(135f, LineAngle.measure(0f, 0f, 10f, 10f).degrees, eps)
    }

    @Test
    fun directionIsIgnored() {
        val a = LineAngle.measure(0f, 0f, 100f, -36f).degrees
        val b = LineAngle.measure(100f, -36f, 0f, 0f).degrees
        assertEquals(a, b, eps)
    }

    @Test
    fun horizontalLeftIsZeroNot180() {
        assertEquals(0f, LineAngle.measure(0f, 0f, -50f, 0f).degrees, eps)
    }

    @Test
    fun snapsNearMultiplesOf45AndKeepsLength() {
        val r = LineAngle.measure(0f, 0f, 100f, 1f) // ~0.57° off horizontal
        assertTrue(r.snapped)
        assertEquals(0f, r.degrees, eps)
        assertEquals(0f, r.endY, eps)
        assertEquals(100.005f, r.endX, 0.01f)

        val v = LineAngle.measure(0f, 0f, 2f, -100f) // ~1.15° off vertical
        assertTrue(v.snapped)
        assertEquals(90f, v.degrees, eps)
        assertEquals(0f, v.endX, eps)
    }

    @Test
    fun noSnapOutsideTolerance() {
        val r = LineAngle.measure(0f, 0f, 100f, -5f) // ~2.86°
        assertFalse(r.snapped)
        assertEquals(100f, r.endX, eps)
        assertEquals(-5f, r.endY, eps)
    }

    @Test
    fun formatting() {
        assertEquals("45°", LineAngle.format(45f))
        assertEquals("37°", LineAngle.format(37.46f))
        assertEquals("0°", LineAngle.format(0.02f))
        assertEquals("0°", LineAngle.format(179.6f))
    }
}
