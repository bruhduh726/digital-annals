package cz.inknotes.vault

import java.io.IOException

/**
 * Turns a vault that mirrored the Nextcloud folder [prefix] into one that mirrors the Nextcloud
 * root: every visible top-level entry moves under `prefix/`. Hidden entries (`.perf/`, temp
 * files) stay at the root, as they are never synced.
 *
 * Crash-safe and restartable: the entries are first renamed one by one into a hidden staging
 * folder (each an atomic rename on the same file system), then the staging folder is renamed to
 * [prefix]. Going through a staging folder also handles a vault that already has a top-level
 * folder named like the first segment of [prefix]. [steps] must persist synchronously; running
 * again after a crash finishes the job. Nothing is copied or deleted.
 */
class VaultMigration(private val fs: VaultFs, private val prefix: String, private val steps: Steps) {

    interface Steps {
        var step: Int
    }

    init {
        require(prefix.isNotEmpty() && prefix.split('/').none { it.isEmpty() || it.startsWith('.') }) { "Bad folder: $prefix" }
    }

    fun moveFiles() {
        if (steps.step < STAGED) {
            fs.mkdirs(STAGING)
            for (e in fs.list("")) {
                if (e.name.startsWith('.')) continue
                // A name can only be in both places if something wrote into the vault between two attempts.
                val target = FileNames.unique("$STAGING/${e.name}") { present(it) }
                fs.rename(e.path, target)
            }
            steps.step = STAGED
        }
        if (steps.step < PLACED) {
            if (present(STAGING)) {
                if (present(prefix)) throw IOException("Cannot move the notes into $prefix: it already exists in the vault")
                prefix.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { fs.mkdirs(it) }
                fs.rename(STAGING, prefix)
            }
            steps.step = PLACED
        }
    }

    /** File or folder at [path]. */
    private fun present(path: String): Boolean {
        val parent = path.substringBeforeLast('/', "")
        return runCatching { fs.list(parent) }.getOrElse { emptyList() }.any { it.path == path }
    }

    companion object {
        const val STAGING = ".inknotes-migration"
        const val NOT_STARTED = 0
        const val STAGED = 1
        const val PLACED = 2

        /** Where the old vault path [path] is once the vault root mirrors the Nextcloud root. */
        fun remap(path: String, prefix: String): String = when {
            prefix.isEmpty() -> path
            path.isEmpty() -> prefix
            path.startsWith('.') -> path // hidden top-level entries stay where they are
            else -> "$prefix/$path"
        }
    }
}
