package cz.inknotes.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import cz.inknotes.ui.AppPrefs
import cz.inknotes.ui.AppScope
import cz.inknotes.ui.RootLayoutMigration
import cz.inknotes.vault.FileVaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import java.io.File
import java.security.MessageDigest

/**
 * Runs syncs one at a time on a background thread and publishes their status. The vault mirrors
 * the user's whole Nextcloud on demand: only files on this device (opened, downloaded or created
 * here) and the [SyncPrefs.offlineFolders] are synced.
 */
object SyncManager {

    data class Status(
        val running: Boolean = false,
        val progress: String? = null,
        /** Summary of the last finished sync. */
        val lastResult: String? = null,
        /** Wall-clock time the last sync finished (0 = never); changes trigger UI refreshes. */
        val finishedAt: Long = 0L,
        val error: String? = null,
        /** Set when a sync stopped because it would delete these files. */
        val pendingDeletion: List<String>? = null,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status
    private val mutex = Mutex()

    fun isReady(context: Context) =
        SyncPrefs(context).isReady && AppPrefs(context).vaultPath != null && RootLayoutMigration.isDone(context)

    /** Syncs everything on this device plus the offline folders. Automatic syncs stay quiet when offline or not set up. */
    fun syncAll(context: Context, manual: Boolean, allowMassDeletion: Boolean = false) {
        val scopes = listOf<SyncScope>(SyncScope.Folder("")) + SyncPrefs(context).offlineFolders.map { SyncScope.Mirror(it) }
        // A manual sync lists every relevant folder, in case the server's folder ETags missed a change.
        run(context, scopes, manual, allowMassDeletion, thorough = manual)
    }

    /** Syncs single files (after a save, rename or delete). */
    fun syncFiles(context: Context, paths: List<String>, manual: Boolean = false) {
        if (paths.isNotEmpty()) run(context, paths.map { SyncScope.File(it) }, manual, allowMassDeletion = false, thorough = false)
    }

    /**
     * Downloads [paths] that are on the server but not on this device (and syncs them if they are),
     * waiting for the result. Afterwards they sync like any other local file.
     */
    suspend fun fetch(context: Context, paths: List<String>): Result<SyncEngine.Report> {
        val app = context.applicationContext
        if (!isReady(app)) return Result.failure(IllegalStateException("Set up Nextcloud sync first"))
        if (!isOnline(app)) return Result.failure(IllegalStateException("Offline"))
        return withContext(Dispatchers.IO) {
            mutex.withLock { runCatching { engine(app).sync(paths.map { SyncScope.File(it) }) } }
        }
    }

    /** Direct children of the server folder [dir], or null when sync is not set up or offline. Blocking. */
    fun listRemote(context: Context, dir: String): List<RemoteEntry>? {
        val app = context.applicationContext
        if (!isReady(app) || !isOnline(app)) return null
        val remote = remoteFs(app) ?: return null
        return try {
            remote.list(dir)
        } catch (_: RemoteNotFoundException) {
            emptyList()
        }
    }

    /** Last server listings per folder, so the browser shows cloud files offline too. */
    fun listingCache(context: Context): ListingCache? {
        val account = SyncPrefs(context).account ?: return null
        val url = NextcloudApi.davUrl(account.server, account.userId, "")
        return ListingCache(File(context.filesDir, "listings/" + sha1(url.toString())))
    }

    /** Paths the last syncs know about (on both sides). Blocking. */
    fun trackedPaths(context: Context): Set<String> {
        val store = stateStore(context) ?: return emptySet()
        return store.load().files.keys
    }

    /** Creates a folder made on this device on the server too, in the background (best effort). */
    fun createRemoteFolder(context: Context, dir: String) {
        val app = context.applicationContext
        if (!isReady(app) || !isOnline(app)) return
        AppScope.launch { runCatching { remoteFs(app)?.mkdirs(dir) }.onFailure { Log.w(TAG, "mkdir $dir", it) } }
    }

    private val deferred = LinkedHashSet<String>()
    private var deferredJob: kotlinx.coroutines.Job? = null

    /**
     * Uploads [paths] once saving has paused for [delayMs] (autosaves while writing would
     * otherwise upload the whole document every half minute). [flushDeferred] uploads at once.
     */
    fun syncFilesSoon(context: Context, paths: List<String>, delayMs: Long = DEFERRED_SYNC_MS) {
        val app = context.applicationContext
        synchronized(deferred) {
            deferred += paths
            deferredJob?.cancel()
            deferredJob = AppScope.launch {
                kotlinx.coroutines.delay(delayMs)
                flushDeferred(app)
            }
        }
    }

    fun flushDeferred(context: Context) {
        val paths = synchronized(deferred) {
            deferredJob = null
            deferred.toList().also { deferred.clear() }
        }
        if (paths.isNotEmpty()) syncFiles(context, paths)
    }

    fun dismissPendingDeletion() = _status.update { it.copy(pendingDeletion = null) }

    private fun run(context: Context, scopes: List<SyncScope>, manual: Boolean, allowMassDeletion: Boolean, thorough: Boolean) {
        val app = context.applicationContext
        if (!isReady(app)) {
            if (manual) _status.update { it.copy(error = "Set up Nextcloud sync first") }
            return
        }
        if (!isOnline(app)) {
            if (manual) _status.update { it.copy(error = "Offline") }
            return
        }
        AppScope.launch {
            mutex.withLock {
                _status.update { it.copy(running = true, progress = "Connecting…", error = null, pendingDeletion = null) }
                val result = runCatching {
                    engine(app).sync(scopes, allowMassDeletion, thorough) { p -> _status.update { it.copy(progress = p) } }
                }
                result.onSuccess { report ->
                    if (report.changes > 0 || report.errors.isNotEmpty()) Log.i(TAG, "sync: ${report.summary()} ${report.errors}")
                    _status.update {
                        it.copy(
                            running = false, progress = null, lastResult = report.summary(),
                            finishedAt = System.currentTimeMillis(),
                            error = report.errors.firstOrNull()?.let { e -> "Some files failed: $e" },
                        )
                    }
                }.onFailure { e ->
                    Log.w(TAG, "sync failed", e)
                    _status.update {
                        when (e) {
                            is SyncEngine.MassDeletionException ->
                                it.copy(running = false, progress = null, pendingDeletion = e.paths, finishedAt = System.currentTimeMillis())
                            else -> it.copy(
                                running = false, progress = null, finishedAt = System.currentTimeMillis(),
                                error = e.message ?: e.javaClass.simpleName,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun remoteFs(context: Context): WebDavRemoteFs? {
        val account = SyncPrefs(context).account ?: return null
        return WebDavRemoteFs(
            NextcloudApi.authedClient(account.loginName, account.appPassword),
            NextcloudApi.davUrl(account.server, account.userId, ""),
        )
    }

    private fun stateStore(context: Context): FileSyncStateStore? {
        val account = SyncPrefs(context).account ?: return null
        val vaultPath = AppPrefs(context).vaultPath ?: return null
        return FileSyncStateStore(stateFile(context, vaultPath, NextcloudApi.davUrl(account.server, account.userId, ""), ROOT_LAYOUT))
    }

    private fun engine(context: Context): SyncEngine {
        val remote = remoteFs(context) ?: throw AuthException()
        val store = stateStore(context) ?: throw AuthException()
        return SyncEngine(FileVaultFs(File(AppPrefs(context).vaultPath!!)), remote, store)
    }

    /**
     * One state file per (vault, server URL) pair: changing either starts a fresh, safe first sync.
     * [layout] keeps the state of the whole-Nextcloud layout apart from any older state for the
     * root URL, which describes a different local layout and must never be reused.
     */
    fun stateFile(context: Context, vaultPath: String, davUrl: HttpUrl, layout: String = ""): File =
        File(context.filesDir, "sync/${sha1("$vaultPath|$davUrl$layout")}.json")

    const val ROOT_LAYOUT = "|root"

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private const val TAG = "InkNotes"
    private const val DEFERRED_SYNC_MS = 120_000L
}
