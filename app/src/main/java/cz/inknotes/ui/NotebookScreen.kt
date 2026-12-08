package cz.inknotes.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.NoteAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cz.inknotes.canvas.InkCanvasView
import cz.inknotes.pdf.PdfStructure
import cz.inknotes.canvas.PageBackground
import cz.inknotes.canvas.BackgroundStyle
import cz.inknotes.canvas.PdfPagesBackground
import cz.inknotes.canvas.PlacedImage
import android.graphics.RectF
import cz.inknotes.live.LiveServer
import cz.inknotes.live.LiveShare
import cz.inknotes.pdf.NotebookFactory
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.Recovery
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Writing on a PDF: a handwritten notebook or any other PDF. Pages scroll vertically; ink is
 * stored as standard annotations (see PdfInk). Saves on Save, Done/back, [AUTOSAVE_MS] after the
 * last stroke and when the app goes to the background; reloads on resume if the file changed
 * elsewhere and there are no local edits. A failed save leaves a rescue copy ([Recovery]).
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
    var imageSelected by remember { mutableStateOf(false) }
    var confirmDeleteImage by remember { mutableStateOf(false) }
    val recovery = remember { recoveryStore(context) }
    var recoveryOffer by remember { mutableStateOf<Recovery.Copy?>(null) }
    /** Rescue copy whose strokes are on the canvas; deleted after the next successful save. */
    var pendingRecovery by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val positions = remember { NotePositions(context) }
    /** True once the note is on screen, so a note closed while still opening keeps its saved position. */
    var shown by remember { mutableStateOf(false) }
    var pageMenu by remember { mutableStateOf(false) }
    /** The notebook's page pattern for the settings dialog; null when it cannot be changed. */
    var pageBackground by remember { mutableStateOf<PageBackground?>(null) }

    fun rememberPosition() {
        val v = canvas
        if (shown && v != null) positions.save(session.path, v)
    }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val v = canvas
        if (uri == null || v == null) return@rememberLauncherForActivityResult
        AppScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { ImageInsert.load(context, uri) } }
            withContext(Dispatchers.Main) {
                loaded.onSuccess { img ->
                    // A reasonable default size: a third of the page width, the image's own aspect ratio.
                    val width = opened?.layout?.width?.div(3f) ?: (v.width / 3f / v.viewport.scale)
                    val height = width * img.bitmap.height / img.bitmap.width
                    v.addImage(PlacedImage(img.bitmap, img.jpeg, v.centerDocX - width / 2f, v.centerDocY - height / 2f, width, height))
                }.onFailure { toast("Couldn't add that image: ${it.message}") }
            }
        }
    }

    /** Copies a document region (page, images, ink) as the snippet to paste into any notebook. */
    fun snip(region: RectF) {
        val v = canvas ?: return
        val bg = v.canvasBackground as? PdfPagesBackground ?: return
        val scale = (SNIPPET_MAX_PX / maxOf(region.width(), region.height())).coerceAtMost(SNIPPET_MAX_SCALE)
        AppScope.launch {
            val copied = runCatching {
                val bmp = withContext(Dispatchers.IO) { bg.renderRegion(region, scale) }
                withContext(Dispatchers.Main) { v.drawRegion(android.graphics.Canvas(bmp), region, scale) }
                withContext(Dispatchers.IO) { Snippets.copy(context, bmp, region.width(), region.height()) }
            }
            withContext(Dispatchers.Main) {
                copied.onSuccess {
                    Toast.makeText(context, "Snippet copied: paste it into any notebook", Toast.LENGTH_SHORT).show()
                    tools.tool = InkCanvasView.Tool.SELECT
                }.onFailure { toast("Couldn't copy the snippet: ${it.message}") }
            }
        }
    }

    /** Places the copied snippet at the centre of the view, at its original size (at most the page width), selected. */
    fun pasteSnippet() {
        val v = canvas ?: return
        val s = Snippets.current ?: return
        val maxWidth = (opened?.layout?.width ?: s.width) * 0.95f
        val f = if (s.width > maxWidth) maxWidth / s.width else 1f
        val w = s.width * f; val h = s.height * f
        v.addImage(PlacedImage(s.image.bitmap, s.image.jpeg, v.centerDocX - w / 2f, v.centerDocY - h / 2f, w, h), select = true)
        tools.tool = InkCanvasView.Tool.SELECT
    }

    /** Uploads after a save: at once, or ([immediate] false, autosaves) when writing pauses. */
    fun syncAfter(r: DocumentStore.SaveResult?, immediate: Boolean = true) {
        if (!SyncPrefs(context).autoAfterSave) return
        if (!immediate) { r?.let { SyncManager.syncFilesSoon(context, listOf(it.path)) }; return }
        SyncManager.flushDeferred(context)
        r?.let { SyncManager.syncFiles(context, listOf(it.path)) }
    }

    /** Shows freshly opened content: pages, strokes, scroll limits; then [scrollToPage] or the [restore]d view. */
    fun show(v: InkCanvasView, o: NotebookSession.Opened, scrollToPage: Int? = null, restore: NotePositions.Position? = null) {
        val file = fs.localFile(session.path) ?: return toast("PDF must be a local file")
        v.canvasBackground = PdfPagesBackground(file, o.layout) { v.redrawBackground() }
        v.viewport.contentHeight = o.layout.totalHeight
        // Share with the PC live viewer before loading, so the loaded strokes are shared too.
        LiveServer.openNotebook(
            session.path.substringAfterLast('/'), file,
            o.layout.slots.map { LiveShare.Page(it.width, it.height, it.top) }, o.layout.width,
        )
        v.loadStrokes(o.strokes)
        v.loadImages(o.images)
        LiveServer.shareImages(v)
        if (scrollToPage != null) o.layout.slots.getOrNull(scrollToPage)?.let { v.scrollToDocY(it.top - 8f) }
        else restore?.let { v.showDocRect(it.x, it.y, it.width, it.height) }
        LiveServer.shareViewport(v)
        currentPage = o.layout.pageAt(v.centerDocY).coerceAtLeast(0)
        pageBackground = session.background?.let(::pageBackgroundOf)
        session.dirty = false
        tools.saveState = SaveState.SAVED
        shown = true
    }

    /** Restyles the pages (saving first); the strokes stay as they are, only the pages are rendered again. */
    fun changeBackground(b: PageBackground) {
        val v = canvas ?: return
        val o = opened ?: return
        if (busy || v.isDrawing) return
        val style = when (b.style) {
            BackgroundStyle.NONE -> NotebookFactory.Style.BLANK
            BackgroundStyle.DOTS -> NotebookFactory.Style.DOTS
            BackgroundStyle.LINES -> NotebookFactory.Style.LINES
            BackgroundStyle.GRID -> NotebookFactory.Style.GRID
        }
        busy = true
        pageBackground = b
        val strokes = v.strokesSnapshot()
        val images = v.imagesSnapshot()
        AppScope.launch {
            val result = runCatching {
                session.lock.withLock {
                    val (r, reopen) = session.setBackground(style, b.spacingMm, strokes, images)
                    r to (if (reopen) session.open() else null)
                }
            }
            withContext(Dispatchers.Main) {
                busy = false
                result.onSuccess { (r, reopened) ->
                    if (reopened != null) {
                        opened = reopened
                        show(v, reopened)
                    } else {
                        val file = fs.localFile(session.path) ?: return@onSuccess
                        v.canvasBackground = PdfPagesBackground(file, o.layout) { v.redrawBackground() }
                        LiveServer.openNotebook(
                            session.path.substringAfterLast('/'), file,
                            o.layout.slots.map { LiveShare.Page(it.width, it.height, it.top) }, o.layout.width,
                        )
                        LiveServer.shareStrokes(v)
                        LiveServer.shareImages(v)
                        LiveServer.shareViewport(v)
                        session.dirty = false
                        tools.saveState = SaveState.SAVED
                    }
                    syncAfter(r)
                }.onFailure {
                    pageBackground = session.background?.let(::pageBackgroundOf)
                    toast("Changing the page background failed: ${it.message ?: it.javaClass.simpleName}")
                }
            }
        }
    }

    fun goToPage(page: Int) {
        val v = canvas ?: return
        val slot = opened?.layout?.slots?.getOrNull(page) ?: return
        v.scrollToDocY(slot.top - 8f)
    }

    fun save(immediateSync: Boolean = true, then: (Result<DocumentStore.SaveResult?>) -> Unit = {}) {
        val v = canvas
        if (v == null || opened == null || !session.dirty) {
            if (immediateSync) syncAfter(null)
            then(Result.success(null)); return
        }
        val strokes = v.strokesSnapshot()
        val images = v.imagesSnapshot()
        val key = session.path
        val pending = pendingRecovery
        session.dirty = false
        tools.saveState = SaveState.SAVING
        AppScope.launch {
            val result = runCatching { session.lock.withLock { session.save(strokes, images) } }
            var rescue: Result<Unit>? = null
            if (result.isFailure) {
                session.dirty = true
                // Keep everything on the canvas in a separate file, so nothing is lost even if the page is left.
                rescue = runCatching {
                    session.lock.withLock { recovery.write(Recovery.Copy(key, System.currentTimeMillis(), session.rescue(strokes))) }
                }
            } else if (pending != null) recovery.delete(pending)
            withContext(Dispatchers.Main) {
                val r = result.getOrNull()
                if (r is DocumentStore.SaveResult.SavedAsConflict) {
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
                syncAfter(r, immediateSync)
                then(result)
            }
        }
    }

    fun close() {
        if (closing || busy || canvas?.isDrawing == true) return
        closing = true
        save { result -> if (result.isFailure) closing = false else onClose() }
    }

    /**
     * Runs a page operation (it saves the strokes and images first), then shows the result: the
     * new state it returns, or the reopened file. [scrollTo] null keeps the current view.
     */
    fun pageOperation(scrollTo: Int?, op: (List<androidx.ink.strokes.Stroke>, List<PlacedImage>) -> Pair<DocumentStore.SaveResult, NotebookSession.Opened?>) {
        val v = canvas ?: return
        if (busy || v.isDrawing) return
        busy = true
        val strokes = v.strokesSnapshot()
        val images = v.imagesSnapshot()
        AppScope.launch {
            val key = session.path
            val result = runCatching {
                session.lock.withLock {
                    val (r, o) = op(strokes, images)
                    r to (o ?: session.open())
                }
            }
            val rescue = result.exceptionOrNull()?.let {
                runCatching { session.lock.withLock { recovery.write(Recovery.Copy(key, System.currentTimeMillis(), session.rescue(strokes))) } }
            }
            withContext(Dispatchers.Main) {
                busy = false
                result.onSuccess { (r, o) ->
                    opened = o
                    show(v, o, scrollTo)
                    syncAfter(r)
                    // The page operation saved everything first, so a rescue copy is no longer needed.
                    pendingRecovery?.let { k -> AppScope.launch { recovery.delete(k) } }
                    pendingRecovery = null
                }.onFailure {
                    saveError = "Adding or deleting the page failed. " + saveFailedMessage(it, rescue!!)
                    if (rescue.isSuccess) pendingRecovery = key
                }
            }
        }
    }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { Snippets.load(context) } }

    LaunchedEffect(session) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                session.lock.withLock { session.open() }
            }
        }
        result.onSuccess {
            opened = it
            recoveryOffer = withContext(Dispatchers.IO) { runCatching { recovery.find(session.path) }.getOrNull() }
            if (it.rotatedPages > 0) toast("This PDF has ${it.rotatedPages} rotated pages; writing on them is not supported yet.")
        }.onFailure {
            toast("Cannot open PDF: ${it.message}")
            onClose()
        }
    }
    // Autosave a while after the last stroke (restarted by every edit).
    LaunchedEffect(tools.editCount) {
        if (tools.editCount == 0) return@LaunchedEffect
        delay(AUTOSAVE_MS)
        if (canvas?.isDrawing == false && !busy && !closing) save(immediateSync = false)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { rememberPosition(); save() }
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
            rememberPosition()
            canvas?.canvasBackground = null
            LiveServer.close()
        }
    }
    BackHandler { close() }

    val o = opened
    if (o == null) {
        Box(Modifier.fillMaxSize()) { CircularProgressIndicator(Modifier.align(Alignment.Center)) }
    } else Column(Modifier.fillMaxSize()) {
        CanvasToolbar(
            state = tools,
            canvas = canvas,
            closing = closing,
            onDone = ::close,
            onSave = { if (canvas?.isDrawing == false && !busy) save() },
            onInsertImage = { pickImage.launch("image/*") },
            onPasteSnippet = ::pasteSnippet,
        ) {
            // Page controls: position, add a page after this one, delete this page.
            VerticalDivider(Modifier.height(28.dp).padding(horizontal = 6.dp))
            // The page counter opens a list of pages to jump to.
            Box {
                TextButton(onClick = { pageMenu = true }, contentPadding = PaddingValues(start = 10.dp, end = 4.dp)) {
                    Text("${currentPage + 1} / ${o.layout.size}", style = MaterialTheme.typography.labelLarge)
                    Icon(Icons.Default.ArrowDropDown, contentDescription = "Go to page")
                }
                DropdownMenu(
                    expanded = pageMenu,
                    onDismissRequest = { pageMenu = false },
                    modifier = Modifier.heightIn(max = 480.dp),
                ) {
                    for (i in 0 until o.layout.size) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Page ${i + 1}",
                                    fontWeight = if (i == currentPage) FontWeight.Bold else FontWeight.Normal,
                                    color = if (i == currentPage) MaterialTheme.colorScheme.primary else Color.Unspecified,
                                )
                            },
                            onClick = { pageMenu = false; goToPage(i) },
                        )
                    }
                }
            }
            if (busy) CircularProgressIndicator(Modifier.padding(8.dp).size(20.dp), strokeWidth = 2.dp)
            else {
                ToolButton(Icons.Default.NoteAdd, "Add a page after this one", onClick = {
                    val after = currentPage
                    pageOperation(null) { strokes, images -> session.insertPageAfter(after, strokes, images) }
                })
                // Kept apart from "add page" so it isn't hit by accident.
                Spacer(Modifier.width(14.dp))
                VerticalDivider(Modifier.height(24.dp))
                Spacer(Modifier.width(14.dp))
                ToolButton(Icons.Default.Delete, "Delete this page", enabled = o.layout.size > 1, onClick = { confirmDelete = true })
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    InkCanvasView(ctx, pageWidth = o.layout.width, unitsPerMm = NotebookFactory.MM).also { v ->
                        tools.bind(v) {
                            session.dirty = true
                            LiveServer.shareStrokes(v)
                            LiveServer.shareImages(v)
                        }
                        v.onViewportChanged = {
                            currentPage = (opened?.layout?.pageAt(v.centerDocY) ?: 0).coerceAtLeast(0)
                            LiveServer.shareViewport(v)
                        }
                        v.onImageSelected = { imageSelected = it }
                        v.onSnip = ::snip
                        canvas = v
                        v.post { show(v, o, restore = positions.load(session.path)) }
                    }
                },
                update = { v -> tools.apply(v) },
            )
            CanvasOverlays(
                state = tools,
                canvas = canvas,
                pageBackground = pageBackground,
                onPageBackground = ::changeBackground,
            )
            if (imageSelected) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
                    shape = RoundedCornerShape(22.dp),
                    tonalElevation = 3.dp,
                    shadowElevation = 4.dp,
                ) {
                    Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Image selected", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { confirmDeleteImage = true }) { Text("Delete") }
                        TextButton(onClick = { canvas?.clearImageSelection() }) { Text("Done") }
                    }
                }
            }
        }
    }

    saveError?.let { msg ->
        SaveFailedDialog(msg, onRetry = { saveError = null; save() }, onDismiss = { saveError = null })
    }

    val offer = recoveryOffer
    if (offer != null && canvas != null && !busy) {
        RecoveryDialog(
            copy = offer,
            onRestore = {
                recoveryOffer = null
                val v = canvas ?: return@RecoveryDialog
                val current = v.strokesSnapshot()
                AppScope.launch {
                    val missing = runCatching { session.lock.withLock { session.restorable(offer, current) } }
                    withContext(Dispatchers.Main) {
                        missing.onSuccess { list ->
                            if (list.isEmpty()) {
                                toast("Nothing was missing: everything in the rescue copy is already saved.")
                                AppScope.launch { recovery.delete(offer.path) }
                            } else {
                                v.addStrokes(list)
                                pendingRecovery = offer.path
                                toast(if (list.size == 1) "Restored 1 stroke" else "Restored ${list.size} strokes")
                                save()
                            }
                        }.onFailure { toast("Restoring failed: ${it.message}") }
                    }
                }
            },
            onDiscard = {
                recoveryOffer = null
                AppScope.launch { recovery.delete(offer.path) }
            },
            onLater = { recoveryOffer = null },
        )
    }

    if (confirmDeleteImage) {
        AlertDialog(
            onDismissRequest = { confirmDeleteImage = false },
            title = { Text("Delete this image?") },
            text = { Text("This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = { confirmDeleteImage = false; canvas?.deleteSelectedImage() }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteImage = false }) { Text("Cancel") } },
        )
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
                    pageOperation((page - 1).coerceAtLeast(0)) { strokes, images -> session.deletePage(page, strokes, images) to null }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

private fun pageBackgroundOf(b: PdfStructure.Background) = PageBackground(
    style = when (b.style) {
        NotebookFactory.Style.BLANK -> BackgroundStyle.NONE
        NotebookFactory.Style.DOTS -> BackgroundStyle.DOTS
        NotebookFactory.Style.LINES -> BackgroundStyle.LINES
        NotebookFactory.Style.GRID -> BackgroundStyle.GRID
    },
    spacingMm = b.spacingMm,
)

/** Longest side of a snippet image in pixels, and its sharpest resolution (pixels per point, 288 dpi). */
private const val SNIPPET_MAX_PX = 2000f
private const val SNIPPET_MAX_SCALE = 4f
