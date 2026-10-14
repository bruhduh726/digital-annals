package cz.inknotes.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cz.inknotes.canvas.InkCanvasView
import cz.inknotes.live.LiveServer
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.DocumentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Edits one sketch file. Saves on Done/back and when the app goes to the background; on resume,
 * reloads the file if it changed elsewhere (sync) and there are no local edits.
 */
@Composable
fun SketchScreen(session: SketchSession, appPrefs: AppPrefs, onClose: (GalleryMessage?) -> Unit) {
    val context = LocalContext.current
    val tools = remember { CanvasToolsState(context) }
    var loaded by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var background by remember { mutableStateOf(tools.prefs.background) }
    var canvas by remember { mutableStateOf<InkCanvasView?>(null) }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    /** Saves if needed on the app-wide IO scope (survives leaving this screen). */
    fun save(then: (Result<DocumentStore.SaveResult?>) -> Unit = {}) {
        val v = canvas
        if (v == null || !loaded || !session.dirty) { then(Result.success(null)); return }
        val strokes = v.strokesSnapshot()
        val bg = background
        val options = appPrefs.svgOptions
        session.dirty = false
        AppScope.launch {
            val result = runCatching { session.lock.withLock { session.save(strokes, bg, options) } }
            if (result.isFailure) session.dirty = true
            withContext(Dispatchers.Main) {
                val r = result.getOrNull()
                if (r is DocumentStore.SaveResult.SavedAsConflict && !closing) {
                    toast("${r.originalPath.substringAfterLast('/')} changed on another device. Your version was saved as ${r.path.substringAfterLast('/')}.")
                }
                result.exceptionOrNull()?.let { toast("Saving failed: ${it.message}") }
                if (r != null && SyncPrefs(context).autoAfterSave) SyncManager.syncFiles(context, listOf(r.path))
                then(result)
            }
        }
    }

    fun close() {
        if (closing || canvas?.isDrawing == true) return
        closing = true
        val wasNew = session.path == null
        save { result ->
            result.onFailure { closing = false; return@save }
            val r = result.getOrNull()
            val name = r?.path?.substringAfterLast('/')
            onClose(
                when {
                    r is DocumentStore.SaveResult.SavedAsConflict ->
                        GalleryMessage("${r.originalPath.substringAfterLast('/')} changed on another device; your version is $name", r.path, savedPath = r.path)
                    r != null && wasNew -> GalleryMessage("Saved $name", r.path, savedPath = r.path)
                    r != null -> GalleryMessage("Saved $name", savedPath = r.path)
                    else -> null
                },
            )
        }
    }

    // Open the file once the canvas exists.
    LaunchedEffect(canvas) {
        val v = canvas ?: return@LaunchedEffect
        if (loaded) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { runCatching { session.lock.withLock { session.load() } } }
        result.onSuccess {
            LiveServer.openSketch(session.path?.substringAfterLast('/') ?: "New sketch", InkCanvasView.SKETCH_PAGE_WIDTH)
            v.loadStrokes(it.strokes)
            LiveServer.shareViewport(v)
            if (session.path != null) background = it.background
            session.dirty = false
            loaded = true
        }.onFailure {
            toast(it.message ?: "Cannot open sketch")
            onClose(null)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { save() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val v = canvas
        if (v == null || !loaded || session.dirty || closing) return@LifecycleEventEffect
        AppScope.launch {
            val reloaded = runCatching {
                session.lock.withLock { if (session.changedExternally()) session.load() else null }
            }.getOrNull()
            if (reloaded != null) withContext(Dispatchers.Main) {
                if (!session.dirty) {
                    v.loadStrokes(reloaded.strokes)
                    background = reloaded.background
                    session.dirty = false
                    toast("Reloaded: the sketch changed on another device")
                }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { LiveServer.close() } }
    BackHandler { close() }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                InkCanvasView(ctx).also { v ->
                    tools.bind(v) {
                        if (loaded) session.dirty = true
                        LiveServer.shareStrokes(v)
                    }
                    v.onViewportChanged = { LiveServer.shareViewport(v) }
                    canvas = v
                }
            },
            update = { v ->
                tools.apply(v)
                v.pageBackground = background
            },
        )
        CanvasTools(
            state = tools,
            canvas = canvas,
            closing = closing,
            onDone = ::close,
            onClear = { canvas?.clearAll() },
            clearLabel = "Clear sketch (undoable)",
            pageBackground = background,
            onPageBackground = { background = it; tools.prefs.background = it; if (loaded) session.dirty = true },
        )
    }
}
