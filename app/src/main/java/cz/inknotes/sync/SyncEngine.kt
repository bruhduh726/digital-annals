package cz.inknotes.sync

import cz.inknotes.vault.FileNames
import cz.inknotes.vault.FileStamp
import cz.inknotes.vault.FileVersion
import cz.inknotes.vault.VaultFs
import java.time.LocalDateTime

/** What to sync: a folder (recursively; "" = whole vault) or a single file. Vault-relative paths. */
sealed interface SyncScope {
    val path: String

    data class Folder(override val path: String) : SyncScope
    data class File(override val path: String) : SyncScope
}

/**
 * Two-way sync between the vault and a server folder.
 *
 * For each file it compares the local file, the server file and the [SyncState] remembered from
 * the last sync, so it can tell new, changed and deleted files apart on both sides:
 *
 * | local  | server | action                                                       |
 * |--------|--------|--------------------------------------------------------------|
 * | same   | same   | nothing                                                      |
 * | changed| same   | upload (or delete on server if deleted locally)              |
 * | same   | changed| download (or delete locally if deleted on server)            |
 * | changed| changed| conflict: local version becomes `name (conflict …).ext`,      |
 * |        |        | server version takes the original name; an edit beats a delete|
 *
 * Nothing is ever overwritten without being kept somewhere. Uploads use ETag preconditions so a
 * server change that lands mid-sync is not overwritten. State is saved after every file, so an
 * interrupted sync resumes cleanly.
 */
class SyncEngine(
    private val local: VaultFs,
    private val remote: RemoteFs,
    private val store: SyncStateStore,
    private val now: () -> LocalDateTime = { LocalDateTime.now() },
) {
    data class Report(
        val uploaded: List<String>,
        val downloaded: List<String>,
        val deletedLocal: List<String>,
        val deletedRemote: List<String>,
        /** Conflict copies created (local versions that were renamed). */
        val conflicts: List<String>,
        /** "path: message" for files that failed; they are retried next time. */
        val errors: List<String>,
    ) {
        val changes: Int get() = uploaded.size + downloaded.size + deletedLocal.size + deletedRemote.size + conflicts.size

        fun summary(): String = buildList {
            if (uploaded.isNotEmpty()) add("${uploaded.size} uploaded")
            if (downloaded.isNotEmpty()) add("${downloaded.size} downloaded")
            val deleted = deletedLocal.size + deletedRemote.size
            if (deleted > 0) add("$deleted deleted")
            if (conflicts.isNotEmpty()) add("${conflicts.size} conflict" + if (conflicts.size > 1) "s" else "")
            if (errors.isNotEmpty()) add("${errors.size} failed")
        }.joinToString(", ").ifEmpty { "Up to date" }
    }

    /** Thrown before touching anything when a sync would delete suspiciously many files. */
    class MassDeletionException(val paths: List<String>) :
        Exception("Sync would delete ${paths.size} files. Confirm to continue.")

    private enum class Action { UPLOAD, DOWNLOAD, DELETE_LOCAL, DELETE_REMOTE, FORGET, BOTH_NEW, CONFLICT }

    private class Planned(val path: String, val action: Action, val local: FileStamp?, val remote: RemoteEntry?, val known: SyncedFile?)

    fun sync(scopes: List<SyncScope>, allowMassDeletion: Boolean = false, progress: (String) -> Unit = {}): Report {
        val state = store.load()
        val localFiles = HashMap<String, FileStamp>()
        val remoteFiles = HashMap<String, RemoteEntry>()
        val paths = sortedSetOf<String>()

        for (scope in scopes) {
            val p = scope.path.trim('/')
            when (scope) {
                is SyncScope.Folder -> {
                    progress("Listing ${p.ifEmpty { "vault" }}…")
                    collectLocal(p, localFiles)
                    collectRemote(p, remoteFiles)
                    state.files.keys.filterTo(paths) { inFolder(it, p) }
                }
                is SyncScope.File -> {
                    if (isIgnored(p)) continue
                    local.stat(p)?.let { localFiles[p] = it }
                    remote.stat(p)?.takeIf { !it.isDirectory }?.let { remoteFiles[p] = it }
                    if (p in state.files) paths += p
                }
            }
        }
        paths += localFiles.keys
        paths += remoteFiles.keys

        // A changed modified time with unchanged content is not an edit (Android can reset mtimes
        // after renames): just remember the new stamp.
        var refreshed = false
        for (p in paths) {
            val l = localFiles[p] ?: continue
            val s = state.files[p] ?: continue
            if (l == s.localStamp || s.hash == null) continue
            val same = runCatching { FileVersion.sha256(local.readBytes(p)) == s.hash }.getOrDefault(false)
            if (same) {
                state.files[p] = s.copy(mtime = l.mtime, size = l.size)
                refreshed = true
            }
        }
        if (refreshed) store.save(state)

        val plan = paths.mapNotNull { p -> plan(p, localFiles[p], remoteFiles[p], state.files[p]) }
        val deletions = plan.filter { it.action == Action.DELETE_LOCAL || it.action == Action.DELETE_REMOTE }
        if (!allowMassDeletion && deletions.size > MASS_DELETE_MIN &&
            deletions.size > state.files.size * MASS_DELETE_FRACTION
        ) {
            throw MassDeletionException(deletions.map { it.path })
        }

        val uploaded = ArrayList<String>(); val downloaded = ArrayList<String>()
        val deletedLocal = ArrayList<String>(); val deletedRemote = ArrayList<String>()
        val conflicts = ArrayList<String>(); val errors = ArrayList<String>()
        val ensuredDirs = HashSet<String>()

        fun ensureRemoteParent(path: String) {
            val dir = path.substringBeforeLast('/', "")
            if (dir.isNotEmpty() && ensuredDirs.add(dir) && remoteFiles.keys.none { it.startsWith("$dir/") }) remote.mkdirs(dir)
        }

        fun upload(path: String, known: SyncedFile?, existsRemotely: Boolean) {
            val stamp = local.stat(path) ?: return
            val bytes = local.readBytes(path)
            ensureRemoteParent(path)
            val etag = remote.upload(
                path, bytes,
                ifMatch = if (existsRemotely) known?.etag else null,
                mustNotExist = !existsRemotely,
            )
            state.files[path] = SyncedFile.of(stamp, etag, bytes)
            uploaded += path
        }

        fun download(path: String, expectedLocal: FileStamp?) {
            val (bytes, etag) = remote.download(path)
            check(local.stat(path) == expectedLocal) { "changed on this device during sync" }
            local.writeAtomic(path, bytes)
            state.files[path] = SyncedFile.of(local.stat(path)!!, etag, bytes)
            downloaded += path
        }

        fun keepBoth(path: String, localStamp: FileStamp) {
            val taken = { c: String -> local.exists(c) || c in remoteFiles || c in state.files }
            val copy = FileNames.unique(FileNames.conflictPath(path, now()), taken)
            check(local.stat(path) == localStamp) { "changed on this device during sync" }
            local.rename(path, copy)
            upload(copy, null, existsRemotely = false)
            uploaded.remove(copy)
            conflicts += copy
            download(path, null)
        }

        for ((i, item) in plan.withIndex()) {
            val p = item.path
            progress("${i + 1}/${plan.size} ${p.substringAfterLast('/')}")
            try {
                when (item.action) {
                    Action.UPLOAD -> upload(p, item.known, existsRemotely = item.remote != null)
                    Action.DOWNLOAD -> download(p, item.local)
                    Action.DELETE_REMOTE -> {
                        remote.delete(p, ifMatch = item.known?.etag)
                        state.files.remove(p)
                        deletedRemote += p
                    }
                    Action.DELETE_LOCAL -> {
                        check(local.stat(p) == item.local) { "changed on this device during sync" }
                        local.delete(p)
                        state.files.remove(p)
                        deletedLocal += p
                    }
                    Action.FORGET -> state.files.remove(p)
                    Action.BOTH_NEW -> {
                        val (bytes, etag) = remote.download(p)
                        if (bytes.contentEquals(local.readBytes(p))) {
                            state.files[p] = SyncedFile.of(item.local!!, etag, bytes)
                        } else {
                            keepBoth(p, item.local!!)
                        }
                    }
                    Action.CONFLICT -> keepBoth(p, item.local!!)
                }
            } catch (e: AuthException) {
                store.save(state)
                throw e
            } catch (e: Exception) {
                errors += "$p: ${e.message ?: e.javaClass.simpleName}"
            }
            store.save(state)
        }
        return Report(uploaded, downloaded, deletedLocal, deletedRemote, conflicts, errors)
    }

    private fun plan(path: String, l: FileStamp?, r: RemoteEntry?, s: SyncedFile?): Planned? {
        val action = if (s == null) {
            when {
                l != null && r != null -> Action.BOTH_NEW
                l != null -> Action.UPLOAD
                r != null -> Action.DOWNLOAD
                else -> null
            }
        } else {
            val localChanged = l != s.localStamp
            val remoteChanged = r?.etag != s.etag
            when {
                !localChanged && !remoteChanged -> null
                localChanged && !remoteChanged -> if (l == null) Action.DELETE_REMOTE else Action.UPLOAD
                !localChanged -> if (r == null) Action.DELETE_LOCAL else Action.DOWNLOAD
                l == null && r == null -> Action.FORGET
                l == null -> Action.DOWNLOAD // edited on the server beats deleted here
                r == null -> Action.UPLOAD // edited here beats deleted on the server
                else -> Action.CONFLICT
            }
        } ?: return null
        return Planned(path, action, l, r, s)
    }

    private fun collectLocal(dir: String, out: MutableMap<String, FileStamp>) {
        val entries = runCatching { local.list(dir) }.getOrElse { return }
        for (e in entries) {
            if (isIgnored(e.path)) continue
            if (e.isDirectory) collectLocal(e.path, out) else out[e.path] = e.stamp
        }
    }

    private fun collectRemote(dir: String, out: MutableMap<String, RemoteEntry>) {
        val entries = try {
            remote.list(dir)
        } catch (_: RemoteNotFoundException) {
            return
        }
        for (e in entries) {
            if (isIgnored(e.path)) continue
            if (e.isDirectory) collectRemote(e.path, out) else out[e.path] = e
        }
    }

    private fun inFolder(path: String, folder: String) = folder.isEmpty() || path.startsWith("$folder/")

    companion object {
        /** Deleting more than this many files, and more than this share of known files, needs confirmation. */
        const val MASS_DELETE_MIN = 5
        const val MASS_DELETE_FRACTION = 0.3

        /** Hidden files (incl. our temp files and .nextcloud/.git folders) and partial uploads. */
        fun isIgnored(path: String): Boolean =
            path.split('/').any { it.startsWith('.') } || path.endsWith(".part") || path.endsWith("~")
    }
}
