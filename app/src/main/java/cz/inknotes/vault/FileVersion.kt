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

        fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun sha256(input: java.io.InputStream): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            return hex(md.digest())
        }

        fun hex(digest: ByteArray): String = digest.joinToString("") { "%02x".format(it) }
    }
}
