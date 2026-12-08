package cz.inknotes.ui

import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cz.inknotes.markdown.NoteEmbeds
import cz.inknotes.markdown.NoteFile
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.FileVaultFs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Process-wide scope for file work that must finish even when a screen closes (saves). */
object AppScope : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.IO)

private sealed interface Screen {
    data object Setup : Screen
    data object Home : Screen
    data object Sync : Screen
    data class Note(val path: String) : Screen
    data class Notebook(val path: String) : Screen

    /**
     * @param returnTo note to go back to when the canvas closes
     * @param insert insert the saved sketch into [returnTo] at its cursor ("New sketch here")
     */
    data class Sketch(val path: String?, val returnTo: String? = null, val insert: Boolean = false) : Screen
}

@Composable
fun AppRoot(onImmersiveChanged: (Boolean) -> Unit, openRequest: String? = null) {
    val context = LocalContext.current
    val prefs = remember { AppPrefs(context) }
    val thumbnails = remember { Thumbnails(context.applicationContext) }
    var vaultPath by remember { mutableStateOf(prefs.vaultPath) }
    val fs = remember(vaultPath) { vaultPath?.let { FileVaultFs(File(it)) } }
    val vaultUsable = fs != null && Environment.isExternalStorageManager() && File(vaultPath!!).isDirectory
    var screen by remember {
        // A document requested at start (validated: an existing note or PDF inside the vault).
        val requested = openRequest?.takeIf { p ->
            vaultUsable && !p.startsWith("/") && p.split('/').none { it == ".." } &&
                (isPdf(p) || p.endsWith(".md", ignoreCase = true)) && fs!!.exists(p)
        }
        mutableStateOf<Screen>(
            when {
                !vaultUsable -> Screen.Setup
                requested == null -> Screen.Home
                isPdf(requested) -> Screen.Notebook(requested)
                else -> Screen.Note(requested)
            },
        )
    }
    var tab by remember { mutableStateOf(HomeTab.NOTES) }
    var notesDir by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<GalleryMessage?>(null) }
    // Open notes keep their editor state (text, cursor, undo) while a sketch is being drawn.
    val editors = remember(vaultPath) { mutableStateMapOf<String, NoteEditorState>() }
    var migrated by remember { mutableStateOf(RootLayoutMigration.isDone(context)) }
    var downloading by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    onImmersiveChanged(screen is Screen.Sketch || screen is Screen.Notebook)

    // Pull changes from other devices whenever the app comes to the foreground.
    LifecycleResumeEffect(vaultPath, migrated) {
        if (vaultUsable && migrated && SyncPrefs(context).autoOnResume) SyncManager.syncAll(context, manual = false)
        onPauseOrDispose { }
    }

    if (vaultUsable && !migrated) {
        RootLayoutMigrationScreen(onDone = { folder ->
            folder?.let { notesDir = it }
            migrated = true
        })
        return
    }

    /**
     * Opens [path] once it is on this device: a file that is only on the server is downloaded
     * first (a note with the images it shows). Images missing from a local note are fetched in
     * the background, for the next time it is shown.
     */
    fun whenLocal(path: String, open: () -> Unit) {
        val f = fs ?: return
        if (f.exists(path)) {
            open()
            if (path.endsWith(".md", ignoreCase = true) && SyncManager.isReady(context)) AppScope.launch {
                val missing = runCatching { NoteEmbeds.imagePaths(path, NoteFile(f, path).load()) }.getOrDefault(emptyList()).filter { !f.exists(it) }
                if (missing.isNotEmpty()) SyncManager.fetch(context, missing)
            }
            return
        }
        downloading = path
        scope.launch {
            val result = SyncManager.fetch(context, listOf(path))
            if (path.endsWith(".md", ignoreCase = true) && f.exists(path)) {
                val missing = withContext(Dispatchers.IO) {
                    runCatching { NoteEmbeds.imagePaths(path, NoteFile(f, path).load()) }.getOrDefault(emptyList()).filter { !f.exists(it) }
                }
                if (missing.isNotEmpty()) SyncManager.fetch(context, missing)
            }
            if (downloading != path) return@launch // cancelled
            downloading = null
            if (f.exists(path)) open()
            else {
                val why = result.exceptionOrNull()?.message ?: result.getOrNull()?.errors?.firstOrNull() ?: "not found on the server"
                Toast.makeText(context, "Could not download ${path.substringAfterLast('/')}: $why", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun openNote(path: String) = whenLocal(path) {
        prefs.addRecentNote(path)
        screen = if (isPdf(path)) Screen.Notebook(path) else Screen.Note(path)
    }

    downloading?.let { path ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Downloading") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(16.dp))
                    Text(path.substringAfterLast('/'))
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { downloading = null }) { Text("Cancel") } },
        )
    }

    when (val s = screen) {
        Screen.Setup -> VaultSetupScreen(
            currentVault = vaultPath,
            onVaultChosen = { path ->
                prefs.vaultPath = path
                vaultPath = path
                notesDir = ""
                screen = Screen.Home
            },
            onCancel = if (vaultUsable) ({ screen = Screen.Home }) else null,
        )
        Screen.Home -> HomeScreen(
            fs = fs!!,
            prefs = prefs,
            thumbnails = thumbnails,
            tab = tab,
            onTab = { tab = it },
            notesDir = notesDir,
            onNotesDir = { notesDir = it },
            message = message,
            onMessageShown = { message = null },
            onOpenNote = ::openNote,
            onOpenSketch = { p -> whenLocal(p) { screen = Screen.Sketch(p) } },
            onNewSketch = { screen = Screen.Sketch(null) },
            onChangeVault = { screen = Screen.Setup },
            onOpenSync = { screen = Screen.Sync },
        )
        Screen.Sync -> SyncSettingsScreen(
            fs = fs!!,
            onChangeVault = { screen = Screen.Setup },
            onBack = { screen = Screen.Home },
        )
        is Screen.Note -> {
            val state = editors.getOrPut(s.path) { NoteEditorState(fs!!, s.path) }
            NoteScreen(
                fs = fs!!,
                state = state,
                prefs = prefs,
                thumbnails = thumbnails,
                onBack = {
                    editors.remove(s.path)
                    tab = HomeTab.NOTES
                    screen = Screen.Home
                },
                onNewSketch = { screen = Screen.Sketch(null, returnTo = s.path, insert = true) },
                onOpenSketch = { screen = Screen.Sketch(it, returnTo = s.path) },
                onOpenNote = { other ->
                    editors.remove(s.path)
                    openNote(other)
                },
            )
        }
        is Screen.Notebook -> {
            val session = remember(s) { NotebookSession(fs!!, s.path) }
            NotebookScreen(fs!!, session, onClose = {
                tab = HomeTab.NOTES
                screen = Screen.Home
            })
        }
        is Screen.Sketch -> {
            val session = remember(s) { SketchSession(fs!!, prefs.inkFolder, s.path) }
            SketchScreen(session, prefs, onClose = { msg ->
                val note = s.returnTo
                if (note != null) {
                    val saved = msg?.savedPath
                    if (s.insert && saved != null) editors[note]?.insertSketch(saved)
                    screen = Screen.Note(note)
                } else {
                    message = msg
                    tab = HomeTab.SKETCHES
                    screen = Screen.Home
                }
            })
        }
    }
}
