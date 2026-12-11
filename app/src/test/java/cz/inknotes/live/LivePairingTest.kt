package cz.inknotes.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePairingTest {

    private class MemStore : LivePairing.Store {
        var saved: Set<String> = emptySet()
        override fun load() = saved
        override fun save(hashes: Set<String>) { saved = hashes }
    }

    @Test
    fun rightCodeGivesATokenThatStaysValid() {
        val store = MemStore()
        val p = LivePairing(store)
        val code = p.code!!
        assertEquals(6, code.length)
        val token = p.pair(code)!!
        assertTrue(p.isPaired(token))
        // Remembered across restarts of the app, and only as a hash.
        assertTrue(LivePairing(store).isPaired(token))
        assertFalse(store.saved.contains(token))
    }

    @Test
    fun codeIsUsedOnce() {
        val p = LivePairing(MemStore())
        val code = p.code!!
        assertNotNull(p.pair(code))
        assertNotEquals(code, p.code)
        // (A new code can repeat by chance; then it is simply valid again.)
        if (p.code != code) assertNull(p.pair(code))
    }

    @Test
    fun wrongCodesLockPairingUntilANewCode() {
        val p = LivePairing(MemStore())
        val code = p.code!!
        val wrong = if (code == "000000") "000001" else "000000"
        repeat(LivePairing.MAX_FAILURES) { assertNull(p.pair(wrong)) }
        assertNull(p.code)
        assertNull(p.pair(code)) // even the right one, now
        p.renewCode()
        assertNotNull(p.pair(p.code!!))
    }

    @Test
    fun unknownTokensAreRefused() {
        val p = LivePairing(MemStore())
        assertFalse(p.isPaired(null))
        assertFalse(p.isPaired(""))
        assertFalse(p.isPaired("0".repeat(48)))
    }

    @Test
    fun forgetAllUnpairsEveryone() {
        val p = LivePairing(MemStore())
        val t1 = p.pair(p.code!!)!!
        val t2 = p.pair(p.code!!)!!
        assertEquals(2, p.pairedCount)
        p.forgetAll()
        assertFalse(p.isPaired(t1))
        assertFalse(p.isPaired(t2))
        assertEquals(0, p.pairedCount)
    }
}
