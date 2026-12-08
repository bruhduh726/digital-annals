package cz.inknotes.sync

import cz.inknotes.vault.FileNames
import cz.inknotes.vault.FileStamp
import cz.inknotes.vault.FileVersion
import cz.inknotes.vault.VaultFs
import java.time.LocalDateTime

/** What to sync: a folder (recursively; "" = whole vault) or a single file. Vault-relative paths. */
sealed interface SyncScope {
    val path: String

    /**
     * On demand: the files below [path] that are on this device or were synced before. Files that
     * exist only on the server stay there (the vault mirrors the whole Nextcloud, which can be huge).
     */
    data class Folder(override val path: String) : SyncScope

    /** Like [Folder], and also downloads every file that exists only on the server. */
    data class Mirror(override val path: String) : SyncScope

    /** One file; also downloads it if it exists only on the server (opening a cloud file). */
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
 *
 * For [SyncScope.Folder] only the folders holding relevant files are listed (depth 1), walking
 * down from the root and skipping folders whose ETag is unchanged since the last complete check
 * ([SyncState.dirs]), so a sync with no server changes costs a single listing of the root.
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

    /**
     * @param thorough list every relevant folder even if its ETag is unchanged (for manual syncs,
     *   in case a server does not propagate folder ETags, e.g. some external storages)
     */
    fun sync(
        scopes: List<SyncScope>,
        allowMassDeletion: Boolean = false,
        thorough: Boolean = false,
        progress: (String) -> Unit = {},
    ): Report {
        val state = store.load()
        val localFiles = HashMap<String, FileStamp>()
        val remoteFiles = HashMap<String, RemoteEntry>()
        val paths = sortedSetOf<String>()
        val mirrored = ArrayList<String>()
        val onDemandFolders = ArrayList<String>()
        val singleFiles = HashSet<String>()

        for (scope in scopes) {
            val p = scope.path.trim('/')
            when (scope) {
                is SyncScope.Folder, is SyncScope.Mirror -> {
                    progress("Listing ${p.ifEmpty { "vault" }}…")
                    collectLocal(p, localFiles)
                    if (scope is SyncScope.Mirror) {
                        collectRemote(p, remoteFiles)
                        mirrored += p
                    } else {
                        onDemandFolders += p
                    }
                    state.files.keys.filterTo(paths) { inFolder(it, p) }
                }
                is SyncScope.File -> {
                    if (isIgnored(p)) continue
                    local.stat(p)?.let { localFiles[p] = it }
                    remote.stat(p)?.takeIf { !it.isDirectory }?.let { remoteFiles[p] = it }
                    if (p in state.files) paths += p
                    singleFiles += p
                }
            }
        }
        paths += localFiles.keys
        paths += remoteFiles.keys

        // Server side of the on-demand files: only these paths are looked up, never the whole tree.
        val lookup = paths.filter { p -> p !in singleFiles && mirrored.none { inFolder(p, it) } }
        if (lookup.isNotEmpty()) progress("Checking the server…")
        val listedDirs = lookupRemote(lookup, state, thorough, remoteFiles)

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
        val conflicts = ArrayList<String>(); val errors = ArrayList<String>(); val failed = ArrayList<String>()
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
            // On demand, remoteFiles does not hold every server file: ask the server about the name too.
            val taken = { c: String -> local.exists(c) || c in remoteFiles || c in state.files || remote.stat(c) != null }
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
                failed += p
            }
            store.save(state)
        }

        // Remember folder ETags only where every remembered file below was checked and none failed,
        // so a skipped folder never hides a pending change. A failure also forgets the ETags of the
        // failed file's folders, so the next sync looks at them again.
        for ((dir, etag) in listedDirs) {
            val complete = onDemandFolders.any { dir == it || inFolder(dir, it) }
            if (complete && failed.none { inFolder(it, dir) }) state.dirs[dir] = etag else state.dirs.remove(dir)
        }
        for (p in failed) ancestors(p).forEach { state.dirs.remove(it) }
        state.dirs.keys.retainAll { d -> state.files.keys.any { inFolder(it, d) } }
        store.save(state)
        return Report(uploaded, downloaded, deletedLocal, deletedRemote, conflicts, errors)
    }

    /**
     * Fills [out] with the server entries of [paths] (absent = not on the server) by listing their
     * folders, walking down from the root. A folder whose ETag matches [SyncState.dirs] is skipped
     * and its remembered files are taken as unchanged, unless [thorough] or it holds a file that
     * was never synced (such a name may already exist on the server). Returns the listed folders
     * with their ETags.
     */
    private fun lookupRemote(paths: List<String>, state: SyncState, thorough: Boolean, out: MutableMap<String, RemoteEntry>): Map<String, String> {
        if (paths.isEmpty()) return emptyMap()
        val wanted = paths.toHashSet()
        val needDirs = HashSet<String>()
        for (p in paths) needDirs += ancestors(p)
        val forced = HashSet<String>()
        for (p in paths) if (p !in state.files) forced += ancestors(p)
        val listed = HashMap<String, String>()

        fun visit(dir: String) {
            val entries = try {
                remote.list(dir)
            } catch (_: RemoteNotFoundException) {
                return // the folder is gone: everything below is absent on the server
            }
            for (e in entries) {
                if (!e.isDirectory) {
                    if (e.path in wanted) out[e.path] = e
                    continue
                }
                if (e.path !in needDirs) continue
                if (!thorough && e.path !in forced && state.dirs[e.path] == e.etag) {
                    for (p in paths) {
                        if (!inFolder(p, e.path)) continue
                        val s = state.files[p] ?: continue
                        out[p] = RemoteEntry(p, false, s.etag, s.size)
                    }
                } else {
                    listed[e.path] = e.etag
                    visit(e.path)
                }
            }
        }
        visit("")
        return listed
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

    /** `a/b/c.md` -> `a`, `a/b` (the root is not included). */
    private fun ancestors(path: String): List<String> {
        val parts = path.split('/')
        return (1 until parts.size).map { parts.subList(0, it).joinToString("/") }
    }

    companion object {
        /** Deleting more than this many files, and more than this share of known files, needs confirmation. */
        const val MASS_DELETE_MIN = 5
        const val MASS_DELETE_FRACTION = 0.3

        /** Hidden files (incl. our temp files and .nextcloud/.git folders) and partial uploads. */
        fun isIgnored(path: String): Boolean =
            path.split('/').any { it.startsWith('.') } || path.endsWith(".part") || path.endsWith("~")
    }
}
