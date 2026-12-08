package cz.inknotes.canvas

import org.junit.Assert.assertEquals
import org.junit.Test

class FingerNavigatorTest {
    private var undos = 0
    private val nav = FingerNavigator(10f, object : FingerNavigator.Listener {
        override fun onPan(dx: Float, dy: Float) {}
        override fun onZoom(factor: Float, focusX: Float, focusY: Float) {}
        override fun onDoubleTap(x: Float, y: Float) {}
        override fun onTwoFingerDoubleTap(x: Float, y: Float) { undos++ }
    })

    private fun twoFingerTap(at: Long, x: Float = 100f) {
        nav.pointerDown(0, x, 100f, at)
        nav.pointerDown(1, x + 50f, 100f, at + 10)
        nav.pointerUp(0, at + 80)
        nav.pointerUp(1, at + 90)
    }

    @Test
    fun singleTwoFingerTapDoesNothing() {
        twoFingerTap(1000)
        assertEquals(0, undos)
    }

    @Test
    fun twoQuickTwoFingerTapsUndoOnce() {
        twoFingerTap(1000)
        twoFingerTap(1300)
        assertEquals(1, undos)
        twoFingerTap(1600) // a third tap starts a new pair
        assertEquals(1, undos)
        twoFingerTap(1900)
        assertEquals(2, undos)
    }

    @Test
    fun slowOrDistantSecondTapDoesNothing() {
        twoFingerTap(1000)
        twoFingerTap(2000)
        assertEquals(0, undos)
        twoFingerTap(3000)
        twoFingerTap(3300, x = 600f)
        assertEquals(0, undos)
    }

    @Test
    fun oneFingerTapInBetweenBreaksThePair() {
        twoFingerTap(1000)
        nav.pointerDown(0, 100f, 100f, 1150); nav.pointerUp(0, 1200)
        twoFingerTap(1300)
        assertEquals(0, undos)
    }
}
