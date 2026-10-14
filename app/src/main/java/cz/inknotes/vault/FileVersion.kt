package cz.inknotes.vault

import java.security.MessageDigest

/**
 * A document as it was opened or last saved. The stamp is the cheap check; the content hash
 * confirms a real change, because Android's media database can reset a file's modified time
 * after an atomic rename (seen on Android 12), which would otherwise look like an edit made
 * elsewhere.
 */
data class FileVersion(val stamp: FileStamp, val sha256: String) {
    companion object {
        fun of(stamp: FileStamp, bytes: ByteArray) = FileVersion(stamp, sha256(bytes))

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
