package cz.inknotes.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditHistoryTest {

    private class Item(val name: String) {
        override fun toString() = name
    }

    private val a = Item("a")
    private val b = Item("b")
    private val c = Item("c")
    private val d = Item("d")

    @Test
    fun addUndoRedo() {
        val h = EditHistory<Item>()
        h.add(listOf(a))
        h.add(listOf(b))
        assertEquals(listOf(a, b), h.items)
        assertTrue(h.undo())
        assertEquals(listOf(a), h.items)
        assertTrue(h.redo())
        assertEquals(listOf(a, b), h.items)
        assertFalse(h.redo())
    }

    @Test
    fun undoRemoveRestoresOriginalOrder() {
        val h = EditHistory<Item>()
        h.add(listOf(a, b, c, d))
        h.remove(listOf(d, b))
        assertEquals(listOf(a, c), h.items)
        h.undo()
        assertEquals(listOf(a, b, c, d), h.items)
        h.redo()
        assertEquals(listOf(a, c), h.items)
    }

    @Test
    fun changeIsOneUndoableStep() {
        val h = EditHistory<Item>()
        h.add(listOf(a, b, c))
        h.change(listOf(b, a), listOf(d))
        assertEquals(listOf(c, d), h.items)
        h.undo()
        assertEquals(listOf(a, b, c), h.items)
        h.redo()
        assertEquals(listOf(c, d), h.items)
    }

    @Test
    fun newEditClearsRedo() {
        val h = EditHistory<Item>()
        h.add(listOf(a))
        h.undo()
        assertTrue(h.canRedo)
        h.add(listOf(b))
        assertFalse(h.canRedo)
        assertEquals(listOf(b), h.items)
    }

    @Test
    fun clearIsUndoable() {
        val h = EditHistory<Item>()
        h.add(listOf(a))
        h.add(listOf(b, c))
        h.clear()
        assertTrue(h.items.isEmpty())
        h.undo()
        assertEquals(listOf(a, b, c), h.items)
    }

    @Test
    fun replaceKeepsPosition() {
        val h = EditHistory<Item>()
        h.add(listOf(a, b, c))
        h.replace(mapOf(b to d))
        assertEquals(listOf(a, d, c), h.items)
        h.undo()
        assertEquals(listOf(a, b, c), h.items)
        h.redo()
        assertEquals(listOf(a, d, c), h.items)
    }

    @Test
    fun replaceSeveralNonAdjacent() {
        val h = EditHistory<Item>()
        val e = Item("e")
        val f = Item("f")
        h.add(listOf(a, b, c, d))
        h.replace(mapOf(d to f, a to e))
        assertEquals(listOf(e, b, c, f), h.items)
        h.undo()
        assertEquals(listOf(a, b, c, d), h.items)
    }

    @Test
    fun undoAddAfterLaterEditsRemovesRightItem() {
        val h = EditHistory<Item>()
        h.add(listOf(a, b))
        h.add(listOf(c))
        h.remove(listOf(a))
        h.undo() // a back at 0
        h.undo() // c removed
        assertEquals(listOf(a, b), h.items)
    }

    @Test
    fun removingUnknownItemIsNoOp() {
        val h = EditHistory<Item>()
        h.add(listOf(a))
        h.remove(listOf(b))
        h.undo()
        assertTrue(h.items.isEmpty())
        assertFalse(h.canUndo)
    }

    @Test
    fun identityNotEquality() {
        val h = EditHistory<String>()
        val x1 = String(charArrayOf('x'))
        val x2 = String(charArrayOf('x'))
        h.add(listOf(x1, x2))
        h.remove(listOf(x2))
        assertEquals(1, h.items.size)
        assertTrue(h.items[0] === x1)
    }

    @Test
    fun undoDepthIsBounded() {
        val h = EditHistory<Item>(maxUndo = 2)
        h.add(listOf(a)); h.add(listOf(b)); h.add(listOf(c))
        assertTrue(h.undo()); assertTrue(h.undo()); assertFalse(h.undo())
        assertEquals(listOf(a), h.items)
    }
}
