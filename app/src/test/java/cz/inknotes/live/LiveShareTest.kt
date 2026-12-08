package cz.inknotes.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class LiveShareTest {

    /** Strokes are just named objects; the "outline" is derived from the name. */
    private class S(val name: String)

    private fun share() = LiveShare<S>(convert = { s -> StrokeShape("#000000", 1f, listOf(listOf(s.name.length.toFloat()))) })

    private val a = S("a")
    private val b = S("bb")
    private val c = S("ccc")

    @Test
    fun firstRequestGetsEverythingThenOnlyDifferences() {
        val share = share()
        val doc = share.open("Notebook", "notebook", 595f, listOf(LiveShare.Page(595f, 842f, 0f)))
        share.update(listOf(a, b))
        val first = share.changes(doc.id, 0, 0)!!
        assertTrue(first.reset)
        assertEquals(2, first.added.size)

        share.update(listOf(a, b, c))
        val second = share.changes(doc.id, first.version, 0)!!
        assertFalse(second.reset)
        assertEquals(listOf(3f), second.added.single().polys.single())
        assertEquals(emptyList<Int>(), second.removed)

        share.update(listOf(b, c)) // a erased
        val third = share.changes(doc.id, second.version, 0)!!
        assertEquals(listOf(first.added.first { it.polys.single() == listOf(1f) }.id), third.removed)
        assertTrue(third.added.isEmpty())
    }

    @Test
    fun addedThenRemovedBetweenPollsIsInvisible() {
        val share = share()
        val doc = share.open("S", "sketch", 1000f, emptyList())
        val v0 = share.changes(doc.id, 0, 0)!!.version
        share.update(listOf(a))
        share.update(emptyList()) // undo
        val ch = share.changes(doc.id, v0, 0)!!
        assertTrue(ch.added.isEmpty())
        assertTrue(ch.removed.isEmpty())
    }

    @Test
    fun noChangeMeansNoNewVersion() {
        val share = share()
        val doc = share.open("S", "sketch", 1000f, emptyList())
        share.update(listOf(a))
        val v = share.changes(doc.id, 0, 0)!!.version
        share.update(listOf(a))
        assertEquals(v, share.changes(doc.id, v, 0)!!.version)
    }

    @Test
    fun anotherDocumentInvalidatesTheOldOne() {
        val share = share()
        val d1 = share.open("one", "sketch", 1000f, emptyList())
        share.open("two", "sketch", 1000f, emptyList())
        assertNull(share.changes(d1.id, 0, 0))
        share.close()
        assertNull(share.currentDoc)
    }

    @Test
    fun longPollWakesUpOnUpdate() {
        val share = share()
        val doc = share.open("S", "sketch", 1000f, emptyList())
        val v = share.changes(doc.id, 0, 0)!!.version
        var result: LiveShare.Changes? = null
        val t = thread { result = share.changes(doc.id, v, 10_000) }
        Thread.sleep(100)
        val started = System.currentTimeMillis()
        share.update(listOf(a))
        t.join(5_000)
        assertEquals(1, result!!.added.size)
        assertTrue(System.currentTimeMillis() - started < 2_000)
    }

    @Test
    fun viewportBelongsToTheOpenDocument() {
        val share = share()
        val doc = share.open("S", "sketch", 1000f, emptyList())
        share.setViewport(1f, 2f, 3f, 4f)
        assertEquals(LiveShare.Viewport(doc.id, 1f, 2f, 3f, 4f), share.viewport())
    }

    @Test
    fun viewportLongPollAnswersOnlyOnChange() {
        val share = share()
        share.open("S", "sketch", 1000f, emptyList())
        share.setViewport(1f, 2f, 3f, 4f)
        val (seq, v) = share.viewport(-1, 5_000)
        assertEquals(1f, v!!.x)
        // Unchanged: waits for the whole timeout.
        var started = System.currentTimeMillis()
        share.setViewport(1f, 2f, 3f, 4f)
        assertEquals(seq, share.viewport(seq, 300).first)
        assertTrue(System.currentTimeMillis() - started >= 290)
        // Changed from another thread: answers at once.
        started = System.currentTimeMillis()
        Thread { Thread.sleep(100); share.setViewport(5f, 2f, 3f, 4f) }.start()
        val (seq2, v2) = share.viewport(seq, 5_000)
        assertTrue(seq2 > seq)
        assertEquals(5f, v2!!.x)
        assertTrue(System.currentTimeMillis() - started < 2_000)
    }
}
