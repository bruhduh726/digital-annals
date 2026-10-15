package cz.inknotes.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import cz.inknotes.ui.AppPrefs
import cz.inknotes.ui.AppScope
import cz.inknotes.vault.FileVaultFs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest

/** Runs syncs one at a time on a background thread and publishes their status. */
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

    fun isReady(context: Context) = SyncPrefs(context).isReady && AppPrefs(context).vaultPath != null

    /** Syncs all configured folders. Automatic syncs stay quiet when offline or not set up. */
    fun syncAll(context: Context, manual: Boolean, allowMassDeletion: Boolean = false) {
        val prefs = SyncPrefs(context)
        run(context, prefs.syncedFolders.map { SyncScope.Folder(it) }, manual, allowMassDeletion)
    }

    /** Syncs single files (after a save, rename or delete) if they lie in a synced folder. */
    fun syncFiles(context: Context, paths: List<String>, manual: Boolean = false) {
        val folders = SyncPrefs(context).syncedFolders
        val scoped = paths.filter { p -> folders.any { it.isEmpty() || p.startsWith("$it/") } }
        if (scoped.isNotEmpty()) run(context, scoped.map { SyncScope.File(it) }, manual, allowMassDeletion = false)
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

    private fun run(context: Context, scopes: List<SyncScope>, manual: Boolean, allowMassDeletion: Boolean) {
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
                val result = runCatching { engine(app).sync(scopes, allowMassDeletion) { p -> _status.update { it.copy(progress = p) } } }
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

    private fun engine(context: Context): SyncEngine {
        val sync = SyncPrefs(context)
        val account = sync.account ?: throw AuthException()
        val vaultPath = AppPrefs(context).vaultPath!!
        val davUrl = NextcloudApi.davUrl(account.server, account.userId, sync.remoteFolder ?: "")
        val remote = WebDavRemoteFs(NextcloudApi.authedClient(account.loginName, account.appPassword), davUrl)
        // One state file per (vault, server folder) pair: changing either starts a fresh, safe first sync.
        val key = MessageDigest.getInstance("SHA-1").digest("$vaultPath|$davUrl".toByteArray()).joinToString("") { "%02x".format(it) }
        val store = FileSyncStateStore(File(context.filesDir, "sync/$key.json"))
        return SyncEngine(FileVaultFs(File(vaultPath)), remote, store)
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private const val TAG = "InkNotes"
    private const val DEFERRED_SYNC_MS = 120_000L
}
