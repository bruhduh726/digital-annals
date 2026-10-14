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
        val stamp: FileStamp

        data class Saved(override val path: String, override val stamp: FileStamp) : SaveResult

        /** The original changed externally; our version went to [path] instead of [originalPath]. */
        data class SavedAsConflict(
            override val path: String,
            override val stamp: FileStamp,
            val originalPath: String,
        ) : SaveResult
    }

    /**
     * @param expected the stamp when the document was opened or last saved; null for a new file.
     */
    fun save(path: String, expected: FileStamp?, bytes: ByteArray): SaveResult {
        val current = fs.stat(path)
        val changedElsewhere = when {
            current == null -> false // new, or deleted elsewhere: writing it back loses nothing
            expected == null -> true // a new document whose name appeared meanwhile
            else -> current != expected
        }
        return if (changedElsewhere) {
            val conflict = FileNames.unique(FileNames.conflictPath(path, now())) { fs.exists(it) }
            fs.writeAtomic(conflict, bytes)
            SaveResult.SavedAsConflict(conflict, fs.stat(conflict)!!, path)
        } else {
            fs.writeAtomic(path, bytes)
            SaveResult.Saved(path, fs.stat(path)!!)
        }
    }

    /** True if the file differs from [expected] (changed or deleted elsewhere). */
    fun changedSince(path: String, expected: FileStamp?): Boolean = fs.stat(path) != expected
}
