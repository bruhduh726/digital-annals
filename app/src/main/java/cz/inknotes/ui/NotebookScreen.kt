package cz.inknotes.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.NoteAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cz.inknotes.canvas.InkCanvasView
import cz.inknotes.canvas.PdfPagesBackground
import cz.inknotes.live.LiveServer
import cz.inknotes.live.LiveShare
import cz.inknotes.pdf.NotebookFactory
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Writing on a PDF: a handwritten notebook or any other PDF. Pages scroll vertically; ink is
 * stored as standard annotations (see PdfInk). Saves on Done/back and when the app goes to the
 * background; reloads on resume if the file changed elsewhere and there are no local edits.
 */
@Composable
fun NotebookScreen(fs: VaultFs, session: NotebookSession, onClose: () -> Unit) {
    val context = LocalContext.current
    val tools = remember { CanvasToolsState(context) }
    var opened by remember { mutableStateOf<NotebookSession.Opened?>(null) }
    var canvas by remember { mutableStateOf<InkCanvasView?>(null) }
    var closing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var currentPage by remember { mutableIntStateOf(0) }
    var confirmDelete by remember { mutableStateOf(false) }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    fun syncAfter(r: DocumentStore.SaveResult?) {
        if (r != null && SyncPrefs(context).autoAfterSave) SyncManager.syncFiles(context, listOf(r.path))
    }

    /** Shows freshly opened content: pages, strokes, scroll limits. */
    fun show(v: InkCanvasView, o: NotebookSession.Opened, scrollToPage: Int? = null) {
        val file = fs.localFile(session.path) ?: return toast("PDF must be a local file")
        v.canvasBackground = PdfPagesBackground(file, o.layout) { v.redrawBackground() }
        v.viewport.contentHeight = o.layout.totalHeight
        // Share with the PC live viewer before loading, so the loaded strokes are shared too.
        LiveServer.openNotebook(
            session.path.substringAfterLast('/'), file,
            o.layout.slots.map { LiveShare.Page(it.width, it.height, it.top) }, o.layout.width,
        )
        v.loadStrokes(o.strokes)
        scrollToPage?.let { p -> o.layout.slots.getOrNull(p)?.let { v.scrollToDocY(it.top - 8f) } }
        LiveServer.shareViewport(v)
        currentPage = o.layout.pageAt(v.centerDocY).coerceAtLeast(0)
        session.dirty = false
    }

    fun save(then: (Result<DocumentStore.SaveResult?>) -> Unit = {}) {
        val v = canvas
        if (v == null || opened == null || !session.dirty) { then(Result.success(null)); return }
        val strokes = v.strokesSnapshot()
        session.dirty = false
        AppScope.launch {
            val result = runCatching { session.lock.withLock { session.save(strokes) } }
            if (result.isFailure) session.dirty = true
            withContext(Dispatchers.Main) {
                val r = result.getOrNull()
                if (r is DocumentStore.SaveResult.SavedAsConflict) {
                    toast("${r.originalPath.substringAfterLast('/')} changed on another device. Your version was saved as ${r.path.substringAfterLast('/')}.")
                }
                result.exceptionOrNull()?.let { toast("Saving failed: ${it.message}") }
                syncAfter(r)
                then(result)
            }
        }
    }

    fun close() {
        if (closing || busy || canvas?.isDrawing == true) return
        closing = true
        save { result -> if (result.isFailure) closing = false else onClose() }
    }

    /** Runs a page operation (it saves the strokes first), then reopens the file. */
    fun pageOperation(scrollTo: Int, op: (List<androidx.ink.strokes.Stroke>) -> DocumentStore.SaveResult) {
        val v = canvas ?: return
        if (busy || v.isDrawing) return
        busy = true
        val strokes = v.strokesSnapshot()
        AppScope.launch {
            val result = runCatching {
                session.lock.withLock {
                    val r = op(strokes)
                    r to session.open()
                }
            }
            withContext(Dispatchers.Main) {
                busy = false
                result.onSuccess { (r, o) ->
                    opened = o
                    show(v, o, scrollTo)
                    syncAfter(r)
                }.onFailure { toast("Page change failed: ${it.message}") }
            }
        }
    }

    LaunchedEffect(session) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                session.lock.withLock { session.open() }
            }
        }
        result.onSuccess {
            opened = it
            if (it.rotatedPages > 0) toast("This PDF has ${it.rotatedPages} rotated pages; writing on them is not supported yet.")
        }.onFailure {
            toast("Cannot open PDF: ${it.message}")
            onClose()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { save() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val v = canvas
        if (v == null || opened == null || session.dirty || closing || busy) return@LifecycleEventEffect
        AppScope.launch {
            val reloaded = runCatching {
                session.lock.withLock { if (session.changedExternally()) session.open() else null }
            }.getOrNull()
            if (reloaded != null) withContext(Dispatchers.Main) {
                if (!session.dirty) {
                    opened = reloaded
                    show(v, reloaded, currentPage)
                    toast("Reloaded: the PDF changed on another device")
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            canvas?.canvasBackground = null
            LiveServer.close()
        }
    }
    BackHandler { close() }

    val o = opened
    Box(Modifier.fillMaxSize()) {
        if (o == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
            return@Box
        }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                InkCanvasView(ctx, pageWidth = o.layout.width, unitsPerMm = NotebookFactory.MM).also { v ->
                    tools.bind(v) {
                        session.dirty = true
                        LiveServer.shareStrokes(v)
                    }
                    v.onViewportChanged = {
                        currentPage = (opened?.layout?.pageAt(v.centerDocY) ?: 0).coerceAtLeast(0)
                        LiveServer.shareViewport(v)
                    }
                    canvas = v
                    v.post { show(v, o) }
                }
            },
            update = { v -> tools.apply(v) },
        )
        CanvasTools(
            state = tools,
            canvas = canvas,
            closing = closing,
            onDone = ::close,
            onClear = {
                o.layout.slots.getOrNull(currentPage)?.let { canvas?.clearRange(it.top - o.layout.gap / 2, it.bottom + o.layout.gap / 2) }
            },
            clearLabel = "Clear page ${currentPage + 1} (undoable)",
        )
        // Page bar: position, add a page after this one, delete this page.
        Surface(
            modifier = Modifier.align(Alignment.TopEnd).padding(10.dp),
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 3.dp,
            shadowElevation = 4.dp,
        ) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${currentPage + 1} / ${o.layout.size}", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(6.dp))
                if (busy) CircularProgressIndicator(Modifier.padding(8.dp).size(20.dp), strokeWidth = 2.dp)
                else {
                    ToolButton(Icons.Default.NoteAdd, "Add a page after this one", onClick = {
                        val after = currentPage
                        pageOperation(after + 1) { strokes -> session.insertPageAfter(after, strokes) }
                    })
                    ToolButton(Icons.Default.Delete, "Delete this page", enabled = o.layout.size > 1, onClick = { confirmDelete = true })
                }
            }
        }
    }

    if (confirmDelete) {
        val page = currentPage
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete page ${page + 1}?") },
            text = { Text("The page and everything written on it are removed. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    pageOperation((page - 1).coerceAtLeast(0)) { strokes -> session.deletePage(page, strokes) }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}
