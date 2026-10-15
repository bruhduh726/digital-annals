package cz.inknotes.vault

/** Last-modified time and size, used to detect changes made by sync or another device. */
data class FileStamp(val mtime: Long, val size: Long)

/** A file or folder inside the vault. [path] is vault-relative with forward slashes. */
data class VaultEntry(val path: String, val isDirectory: Boolean, val stamp: FileStamp) {
    val name: String get() = path.substringAfterLast('/')
}

/**
 * File access restricted to one vault folder. Paths are vault-relative with forward slashes.
 * Kept behind an interface so a Storage Access Framework implementation can replace
 * [FileVaultFs] later.
 */
interface VaultFs {
    /** Absolute location of the vault, for display. */
    val rootDescription: String

    fun list(dir: String): List<VaultEntry>
    fun stat(path: String): FileStamp?
    fun exists(path: String): Boolean = stat(path) != null
    fun readBytes(path: String): ByteArray

    /**
     * Writes via a hidden temp file in the same folder, fsync and rename, so sync never sees a
     * half-written file.
     */
    fun writeAtomic(path: String, bytes: ByteArray) = writeAtomic(path) { it.write(bytes) }

    /** Like [writeAtomic], with the content streamed by [write] (large files need no byte array). */
    fun writeAtomic(path: String, write: (java.io.OutputStream) -> Unit)

    /** SHA-256 of the file's content (hex). */
    fun sha256(path: String): String = FileVersion.sha256(readBytes(path))

    /** Renames within the vault; fails if [to] exists. */
    fun rename(from: String, to: String)
    fun delete(path: String)
    fun mkdirs(dir: String)

    /** Deletes leftover temp files from interrupted writes in [dir]. Returns how many. */
    fun cleanTempFiles(dir: String): Int

    /** The file on disk, for APIs that need one (e.g. Android's PdfRenderer); null if not local. */
    fun localFile(path: String): java.io.File? = null

    companion object {
        const val TEMP_SUFFIX = ".inknotes-tmp"

        fun tempNameFor(name: String) = ".$name$TEMP_SUFFIX"

        fun isTempName(name: String) = name.startsWith(".") && name.endsWith(TEMP_SUFFIX)
    }
}

class VaultAccessException(message: String) : Exception(message)
