package cz.inknotes.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import cz.inknotes.vault.Recovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Edits one sketch file. Saves on Save, Done/back, [AUTOSAVE_MS] after the last stroke and when
 * the app goes to the background; on resume, reloads the file if it changed elsewhere (sync) and
 * there are no local edits. A failed save leaves a rescue copy ([Recovery]).
 */
@Composable
fun SketchScreen(session: SketchSession, appPrefs: AppPrefs, onClose: (GalleryMessage?) -> Unit) {
    val context = LocalContext.current
    val tools = remember { CanvasToolsState(context) }
    var loaded by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var background by remember { mutableStateOf(tools.prefs.background) }
    var canvas by remember { mutableStateOf<InkCanvasView?>(null) }
    val recovery = remember { recoveryStore(context) }
    var recoveryOffer by remember { mutableStateOf<Recovery.Copy?>(null) }
    /** Rescue copy whose strokes are on the canvas; deleted after the next successful save. */
    var pendingRecovery by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    /** Saves if needed on the app-wide IO scope (survives leaving this screen). */
    fun save(immediateSync: Boolean = true, then: (Result<DocumentStore.SaveResult?>) -> Unit = {}) {
        val v = canvas
        if (v == null || !loaded || !session.dirty) {
            if (immediateSync && SyncPrefs(context).autoAfterSave) SyncManager.flushDeferred(context)
            then(Result.success(null)); return
        }
        val strokes = v.strokesSnapshot()
        val bg = background
        val options = appPrefs.svgOptions
        val key = session.recoveryKey
        val pending = pendingRecovery
        session.dirty = false
        tools.saveState = SaveState.SAVING
        AppScope.launch {
            val result = runCatching { session.lock.withLock { session.save(strokes, bg, options) } }
            var rescue: Result<Unit>? = null
            if (result.isFailure) {
                session.dirty = true
                rescue = runCatching {
                    session.lock.withLock { recovery.write(Recovery.Copy(key, System.currentTimeMillis(), session.rescue(strokes))) }
                }
            } else if (pending != null) recovery.delete(pending)
            withContext(Dispatchers.Main) {
                val r = result.getOrNull()
                if (r is DocumentStore.SaveResult.SavedAsConflict && !closing) {
                    toast("${r.originalPath.substringAfterLast('/')} changed on another device. Your version was saved as ${r.path.substringAfterLast('/')}.")
                }
                result.exceptionOrNull()?.let { e ->
                    saveError = saveFailedMessage(e, rescue!!)
                    if (rescue.isSuccess) pendingRecovery = key
                }
                if (result.isSuccess && pendingRecovery == pending) pendingRecovery = null
                tools.saveState = when {
                    result.isFailure -> SaveState.FAILED
                    session.dirty -> SaveState.UNSAVED
                    else -> SaveState.SAVED
                }
                if (SyncPrefs(context).autoAfterSave) {
                    // Autosaves upload when writing pauses; other saves (and anything deferred) at once.
                    if (!immediateSync) r?.let { SyncManager.syncFilesSoon(context, listOf(it.path)) }
                    else { SyncManager.flushDeferred(context); r?.let { SyncManager.syncFiles(context, listOf(it.path)) } }
                }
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
            tools.saveState = SaveState.SAVED
            loaded = true
            recoveryOffer = withContext(Dispatchers.IO) { runCatching { recovery.find(session.recoveryKey) }.getOrNull() }
        }.onFailure {
            toast(it.message ?: "Cannot open sketch")
            onClose(null)
        }
    }
    // Autosave a while after the last stroke (restarted by every edit).
    LaunchedEffect(tools.editCount) {
        if (tools.editCount == 0 || !loaded) return@LaunchedEffect
        delay(AUTOSAVE_MS)
        if (canvas?.isDrawing == false && !closing) save(immediateSync = false)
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
                    tools.saveState = SaveState.SAVED
                    toast("Reloaded: the sketch changed on another device")
                }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { LiveServer.close() } }
    BackHandler { close() }

    Column(Modifier.fillMaxSize()) {
        CanvasToolbar(
            state = tools,
            canvas = canvas,
            closing = closing,
            onDone = ::close,
            onSave = { if (canvas?.isDrawing == false) save() },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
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
            CanvasOverlays(
                state = tools,
                canvas = canvas,
                pageBackground = background,
                onPageBackground = { background = it; tools.prefs.background = it; if (loaded) { session.dirty = true; tools.saveState = SaveState.UNSAVED } },
            )
        }
    }

    saveError?.let { msg ->
        SaveFailedDialog(msg, onRetry = { saveError = null; save() }, onDismiss = { saveError = null })
    }

    val offer = recoveryOffer
    if (offer != null && loaded) {
        RecoveryDialog(
            copy = offer,
            onRestore = {
                recoveryOffer = null
                val v = canvas ?: return@RecoveryDialog
                val missing = session.restorable(offer, v.strokesSnapshot())
                if (missing.isEmpty()) {
                    toast("Nothing was missing: everything in the rescue copy is already saved.")
                    AppScope.launch { recovery.delete(offer.path) }
                } else {
                    v.addStrokes(missing)
                    pendingRecovery = offer.path
                    toast(if (missing.size == 1) "Restored 1 stroke" else "Restored ${missing.size} strokes")
                    save()
                }
            },
            onDiscard = {
                recoveryOffer = null
                AppScope.launch { recovery.delete(offer.path) }
            },
            onLater = { recoveryOffer = null },
        )
    }
}
