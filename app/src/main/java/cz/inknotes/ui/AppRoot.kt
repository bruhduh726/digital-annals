package cz.inknotes.ui

import android.os.Environment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.FileVaultFs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

    onImmersiveChanged(screen is Screen.Sketch || screen is Screen.Notebook)

    // Pull changes from other devices whenever the app comes to the foreground.
    LifecycleResumeEffect(vaultPath) {
        if (vaultUsable && SyncPrefs(context).autoOnResume) SyncManager.syncAll(context, manual = false)
        onPauseOrDispose { }
    }

    fun openNote(path: String) {
        prefs.addRecentNote(path)
        screen = if (isPdf(path)) Screen.Notebook(path) else Screen.Note(path)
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
            onOpenSketch = { screen = Screen.Sketch(it) },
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
