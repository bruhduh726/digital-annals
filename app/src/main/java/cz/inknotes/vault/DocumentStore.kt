package cz.inknotes.vault

import java.time.LocalDateTime

/**
 * Saves documents without overwriting changes that arrived from elsewhere (e.g. Nextcloud sync):
 * if the file changed since it was opened, the save goes to a conflict copy instead.
 */
class DocumentStore(
    private val fs: VaultFs,
    private val now: () -> LocalDateTime = { LocalDateTime.now() },
) {
    sealed interface SaveResult {
        val path: String
        val version: FileVersion

        data class Saved(override val path: String, override val version: FileVersion) : SaveResult

        /** The original changed externally; our version went to [path] instead of [originalPath]. */
        data class SavedAsConflict(
            override val path: String,
            override val version: FileVersion,
            val originalPath: String,
        ) : SaveResult
    }

    /**
     * @param expected the version when the document was opened or last saved; null for a new file.
     */
    fun save(path: String, expected: FileVersion?, bytes: ByteArray): SaveResult {
        val changedElsewhere = when {
            !fs.exists(path) -> false // new, or deleted elsewhere: writing it back loses nothing
            expected == null -> true // a new document whose name appeared meanwhile
            else -> !matches(path, expected)
        }
        return if (changedElsewhere) {
            val conflict = FileNames.unique(FileNames.conflictPath(path, now())) { fs.exists(it) }
            fs.writeAtomic(conflict, bytes)
            SaveResult.SavedAsConflict(conflict, FileVersion.of(fs.stat(conflict)!!, bytes), path)
        } else {
            fs.writeAtomic(path, bytes)
            SaveResult.Saved(path, FileVersion.of(fs.stat(path)!!, bytes))
        }
    }

    /** True if the file's content differs from [expected] (changed or deleted elsewhere). */
    fun changedSince(path: String, expected: FileVersion?): Boolean =
        if (expected == null) fs.exists(path) else !matches(path, expected)

    /** Same stamp, or (stamp reset by the system) same content. */
    private fun matches(path: String, expected: FileVersion): Boolean {
        val current = fs.stat(path) ?: return false
        if (current == expected.stamp) return true
        return FileVersion.sha256(fs.readBytes(path)) == expected.sha256
    }
}
