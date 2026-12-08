package cz.inknotes.ui

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import cz.inknotes.sync.FileSyncStateStore
import cz.inknotes.sync.NextcloudApi
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.FileVaultFs
import cz.inknotes.vault.Recovery
import cz.inknotes.vault.VaultMigration
import java.io.File

/**
 * One-time switch from "the vault mirrors one Nextcloud folder" to "the vault mirrors the whole
 * Nextcloud": the notes move from the vault root to `<old server folder>/…` (see [VaultMigration])
 * and everything stored by vault path follows (sync state, recent notes, sketch folder, note
 * positions, rescue copies). Each step is idempotent and progress is committed synchronously,
 * so after a crash or error the next start simply runs it again. Sync stays off until it is done.
 */
object RootLayoutMigration {
    private const val PREFS = "app"
    private const val KEY_STEP = "root_layout_step"
    private const val KEY_PREFIX = "root_layout_prefix"
    private const val KEY_RECOVERY_TODO = "root_layout_recovery_todo"
    private const val MARKER = "\u0000root_layout_remapped"
    private const val DONE = 3

    fun isDone(context: Context) = prefs(context).getInt(KEY_STEP, 0) >= DONE

    /**
     * Runs (or finishes) the migration; blocking, file work. Returns the folder the notes now live
     * in, or null if nothing had to move.
     */
    fun run(context: Context): String? {
        val prefs = prefs(context)
        if (isDone(context)) return null
        val appPrefs = AppPrefs(context)
        val sync = SyncPrefs(context)
        val vaultPath = appPrefs.vaultPath
        val legacyFolder = sync.legacyRemoteFolder
        if (vaultPath == null || legacyFolder == null) {
            // No vault yet, or sync was never set up: nothing mirrors a server folder, so nothing moves.
            // Once connected, the vault root is the Nextcloud root.
            prefs.edit().putInt(KEY_STEP, DONE).commit()
            return null
        }
        // The folder is fixed when the migration starts, so a restart continues the same move.
        val prefix = prefs.getString(KEY_PREFIX, null) ?: legacyFolder.also { prefs.edit().putString(KEY_PREFIX, it).commit() }
        val remap = { p: String -> VaultMigration.remap(p, prefix) }
        Log.i(TAG, "root layout migration: vault=$vaultPath prefix=$prefix step=${prefs.getInt(KEY_STEP, 0)}")

        if (prefix.isNotEmpty()) {
            val steps = object : VaultMigration.Steps {
                override var step: Int
                    get() = prefs.getInt(KEY_STEP, 0)
                    set(v) { prefs.edit().putInt(KEY_STEP, v).commit() }
            }
            VaultMigration(FileVaultFs(File(vaultPath)), prefix, steps).moveFiles()
        }

        // Sync state: the old state (keyed by the old server folder) under the new paths. Rewritten
        // from the untouched old file on every attempt, so repeating it is harmless.
        val server = sync.server
        val userId = sync.userId
        if (server != null && userId != null) {
            val old = SyncManager.stateFile(context, vaultPath, NextcloudApi.davUrl(server, userId, prefix))
            if (old.isFile) {
                val state = FileSyncStateStore(old).load().remapped(remap)
                FileSyncStateStore(SyncManager.stateFile(context, vaultPath, NextcloudApi.davUrl(server, userId, ""), SyncManager.ROOT_LAYOUT))
                    .save(state)
            }
        } // Logged out: the old state can't be identified; the next sync compares contents (safe, no deletions).

        if (prefix.isNotEmpty()) {
            appPrefs.remapPathsOnce(MARKER, remap)
            NotePositions(context).remapPathsOnce(MARKER, remap)
            val recovery = recoveryStore(context)
            if (!prefs.contains(KEY_RECOVERY_TODO)) {
                prefs.edit().putStringSet(KEY_RECOVERY_TODO, recovery.paths().filter { it != Recovery.NEW_SKETCH }.toSet()).commit()
            }
            val todo = HashSet(prefs.getStringSet(KEY_RECOVERY_TODO, emptySet())!!)
            for (p in todo.toList()) {
                recovery.move(p, remap(p))
                todo -= p
                prefs.edit().putStringSet(KEY_RECOVERY_TODO, HashSet(todo)).commit()
            }
        }

        // The old server folder (or the folders chosen in it) keeps syncing completely, as before;
        // the rest of the Nextcloud is on demand.
        val legacySynced = sync.legacySyncedFolders
        sync.offlineFolders = if (legacySynced.contains("")) setOfNotNull(prefix.ifEmpty { null }) else legacySynced.map(remap).toSet()

        prefs.edit().putInt(KEY_STEP, DONE).commit()
        Log.i(TAG, "root layout migration done")
        return prefix.ifEmpty { null }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private const val TAG = "InkNotes"
}

/** Runs [RootLayoutMigration] before anything else touches the vault; on failure offers a retry. */
@Composable
fun RootLayoutMigrationScreen(onDone: (folder: String?) -> Unit) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(attempt) {
        error = null
        val result = withContext(Dispatchers.IO) { runCatching { RootLayoutMigration.run(context.applicationContext) } }
        result.onSuccess(onDone).onFailure {
            Log.w("InkNotes", "root layout migration failed", it)
            error = it.message ?: it.javaClass.simpleName
        }
    }
    Column(
        Modifier.fillMaxSize().padding(48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val e = error
        if (e == null) {
            CircularProgressIndicator()
            Text("Arranging your notes in their Nextcloud folders…")
        } else {
            Text("Your notes could not be rearranged yet", style = MaterialTheme.typography.titleMedium)
            Text("$e\n\nNothing was deleted. Sync stays off until this has worked; it continues where it stopped.")
            Button(onClick = { attempt++ }) { Text("Try again") }
        }
    }
}
