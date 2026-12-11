package cz.inknotes.live

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Who may use the live viewer over Wi-Fi. A browser pairs once by entering the 6-digit [code]
 * shown on the tablet and gets a random token (kept in a cookie), which it sends from then on.
 * Only hashes of tokens are stored ([Store]), so the stored list can't be replayed.
 *
 * A code is used once: it is replaced after a successful pairing. After [MAX_FAILURES] wrong codes
 * pairing is locked ([code] is null) until the user asks for a new code on the tablet, so the
 * code can't be guessed by trying, however many attempts an attacker on the network makes.
 * Plain Kotlin, so it is unit tested.
 */
class LivePairing(private val store: Store, private val random: SecureRandom = SecureRandom()) {

    interface Store {
        fun load(): Set<String>
        fun save(hashes: Set<String>)
    }

    /** The code a new computer must enter, or null while pairing is locked after wrong codes. */
    @Volatile var code: String? = newCode()
        private set

    private var failures = 0
    @Volatile private var hashes: Set<String> = store.load()

    val pairedCount: Int get() = hashes.size

    /** A fresh code (also unlocks pairing after too many wrong codes). */
    @Synchronized
    fun renewCode() {
        code = newCode()
        failures = 0
    }

    /**
     * The token for a browser that entered [attempt], or null if it is not the current code
     * (or pairing is locked).
     */
    @Synchronized
    fun pair(attempt: String): String? {
        val current = code ?: return null
        if (MessageDigest.isEqual(attempt.trim().toByteArray(), current.toByteArray())) {
            val token = hex(ByteArray(TOKEN_BYTES).also(random::nextBytes))
            hashes = hashes + hash(token)
            store.save(hashes)
            renewCode()
            return token
        }
        failures++
        if (failures >= MAX_FAILURES) code = null
        return null
    }

    fun isPaired(token: String?): Boolean = token != null && token.length == 2 * TOKEN_BYTES && hash(token) in hashes

    /** Forgets every paired computer; they have to enter a code again. */
    @Synchronized
    fun forgetAll() {
        hashes = emptySet()
        store.save(hashes)
        renewCode()
    }

    private fun newCode() = "%06d".format(random.nextInt(1_000_000))

    companion object {
        const val MAX_FAILURES = 5
        private const val TOKEN_BYTES = 24

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun hash(token: String) = hex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))
    }
}
