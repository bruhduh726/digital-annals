package cz.inknotes.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.HighlightAlt
import androidx.compose.material.icons.filled.HorizontalRule
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cz.inknotes.canvas.BackgroundStyle
import cz.inknotes.canvas.InkCanvasView
import cz.inknotes.canvas.PageBackground
import cz.inknotes.canvas.InkCanvasView.Tool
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
    val prefs = remember { CanvasPrefs(context) }
    var loaded by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val colors = remember { mutableStateListOf<Int>().apply { addAll(prefs.loadColors()) } }
    val sizes = remember { mutableStateListOf<Float>().apply { addAll(prefs.loadSizes()) } }
    var colorIndex by remember { mutableIntStateOf(prefs.colorIndex.coerceIn(0, colors.lastIndex)) }
    var sizeIndex by remember { mutableIntStateOf(prefs.sizeIndex.coerceIn(0, sizes.lastIndex)) }
    var tool by remember { mutableStateOf(Tool.PEN) }
    var prediction by remember { mutableStateOf(prefs.usePrediction) }
    var holdToStraighten by remember { mutableStateOf(prefs.holdToStraighten) }
    var locked by remember { mutableStateOf(prefs.locked) }
    var background by remember { mutableStateOf(prefs.background) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(true) }
    var canvas by remember { mutableStateOf<InkCanvasView?>(null) }
    var editingColor by remember { mutableStateOf<Int?>(null) }
    var editingSize by remember { mutableStateOf<Int?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var selectionCount by remember { mutableIntStateOf(0) }

    // Picking a color or width restyles a selection, and switches from the eraser back to the pen.
    fun drawingTool() {
        if (tool == Tool.ERASER) tool = Tool.PEN
    }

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
            v.loadStrokes(it.strokes)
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
    BackHandler { close() }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                InkCanvasView(ctx).also { v ->
                    v.onHistoryChanged = { u, r ->
                        canUndo = u; canRedo = r
                        if (loaded) session.dirty = true
                    }
                    v.onSelectionChanged = { selectionCount = it }
                    canvas = v
                }
            },
            update = { v ->
                v.tool = tool
                v.penColor = colors[colorIndex]
                v.penSize = sizes[sizeIndex]
                v.usePrediction = prediction
                v.holdToStraighten = holdToStraighten
                v.locked = locked
                v.pageBackground = background
            },
        )

        Surface(
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 6.dp),
            shape = RoundedCornerShape(14.dp),
            tonalElevation = 3.dp,
            shadowElevation = 4.dp,
        ) {
            if (!expanded) {
                ToolButton(Icons.Default.Menu, "Show toolbar", onClick = { expanded = true })
            } else {
                Column(
                    Modifier
                        .width(TOOLBAR_WIDTH)
                        .verticalScroll(rememberScrollState())
                        .padding(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Section {
                        ToolButton(Icons.Default.Check, "Done (save and close)", enabled = !closing, onClick = { close() })
                        ToolButton(Icons.Default.ChevronLeft, "Hide toolbar", onClick = { expanded = false })
                    }
                    Section {
                        ToolButton(Icons.Default.Edit, "Pen", selected = tool == Tool.PEN, onClick = { tool = Tool.PEN })
                        EraserButton(selected = tool == Tool.ERASER, onClick = { tool = Tool.ERASER })
                        ToolButton(Icons.Default.HorizontalRule, "Straight line", selected = tool == Tool.LINE, onClick = { tool = Tool.LINE })
                        ToolButton(Icons.Default.HighlightAlt, "Lasso select", selected = tool == Tool.SELECT, onClick = { tool = Tool.SELECT })
                        ToolButton(Icons.AutoMirrored.Filled.Undo, "Undo", enabled = canUndo, onClick = { canvas?.undo() })
                        ToolButton(Icons.AutoMirrored.Filled.Redo, "Redo", enabled = canRedo, onClick = { canvas?.redo() })
                    }
                    Divider()
                    Section {
                        sizes.forEachIndexed { i, size ->
                            SizeDot(
                                size = size,
                                color = Color(colors[colorIndex]),
                                selected = i == sizeIndex && tool != Tool.ERASER,
                                onClick = { sizeIndex = i; prefs.sizeIndex = i; canvas?.resizeSelection(size); drawingTool() },
                                onLongClick = { editingSize = i },
                            )
                        }
                    }
                    Divider()
                    Section {
                        colors.forEachIndexed { i, c ->
                            ColorSwatch(
                                color = Color(c),
                                selected = i == colorIndex,
                                onClick = { colorIndex = i; prefs.colorIndex = i; canvas?.recolorSelection(c); drawingTool() },
                                onLongClick = { editingColor = i },
                            )
                        }
                    }
                    Divider()
                    Section {
                        ToolButton(
                            if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                            if (locked) "Unlock page position" else "Lock page position",
                            selected = locked,
                            onClick = { locked = !locked; prefs.locked = locked },
                        )
                        ToolButton(Icons.Default.GridOn, "Page and pen settings", onClick = { showSettings = true })
                    }
                }
            }
        }

        if (selectionCount > 0) {
            Surface(
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
                shape = RoundedCornerShape(22.dp),
                tonalElevation = 3.dp,
                shadowElevation = 4.dp,
            ) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (selectionCount == 1) "1 stroke selected" else "$selectionCount strokes selected",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { canvas?.copySelection() }) { Text("Copy") }
                    TextButton(onClick = { canvas?.deleteSelection() }) { Text("Delete") }
                    TextButton(onClick = { canvas?.clearSelection() }) { Text("Done") }
                }
            }
        }
    }

    editingColor?.let { slot ->
        ColorDialog(
            initial = colors[slot],
            onDismiss = { editingColor = null },
            onPick = { picked ->
                colors[slot] = picked
                prefs.save(colors, sizes)
                colorIndex = slot; prefs.colorIndex = slot
                editingColor = null
            },
        )
    }
    editingSize?.let { slot ->
        SizeDialog(
            initial = sizes[slot],
            color = Color(colors[colorIndex]),
            onDismiss = { editingSize = null },
            onPick = { picked ->
                sizes[slot] = picked
                prefs.save(colors, sizes)
                sizeIndex = slot; prefs.sizeIndex = slot
                editingSize = null
            },
        )
    }
    if (showSettings) {
        SettingsDialog(
            background = background,
            holdToStraighten = holdToStraighten,
            prediction = prediction,
            onBackground = { background = it; prefs.background = it; if (loaded) session.dirty = true },
            onHoldToStraighten = { holdToStraighten = it; prefs.holdToStraighten = it },
            onPrediction = { prediction = it; prefs.usePrediction = it },
            onClearPage = { canvas?.clearAll(); showSettings = false },
            onDismiss = { showSettings = false },
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SettingsDialog(
    background: PageBackground,
    holdToStraighten: Boolean,
    prediction: Boolean,
    onBackground: (PageBackground) -> Unit,
    onHoldToStraighten: (Boolean) -> Unit,
    onPrediction: (Boolean) -> Unit,
    onClearPage: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Page and pen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Background", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BackgroundStyle.entries.forEach { s ->
                        FilterChip(
                            selected = background.style == s,
                            onClick = { onBackground(background.copy(style = s)) },
                            label = { Text(s.name.lowercase().replaceFirstChar { it.uppercase() }) },
                        )
                    }
                }
                Text("Spacing", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PageBackground.SPACINGS_MM.forEach { mm ->
                        FilterChip(
                            selected = background.spacingMm == mm,
                            enabled = background.style != BackgroundStyle.NONE,
                            onClick = { onBackground(background.copy(spacingMm = mm)) },
                            label = { Text("${mm.toInt()} mm") },
                        )
                    }
                }
                HorizontalDivider()
                SwitchRow("Hold pen still to straighten line", holdToStraighten, onHoldToStraighten)
                SwitchRow("Motion prediction", prediction, onPrediction)
                HorizontalDivider()
                TextButton(onClick = onClearPage) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(8.dp))
                    Text("Clear page (undoable)", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private val TOOLBAR_WIDTH = 88.dp
private val BUTTON = 40.dp

/** Toolbar preview size of one document unit (roughly its on-screen size at fit width). */
private const val PREVIEW_DP_PER_UNIT = 1.4f

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Section(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        maxItemsInEachRow = 2,
    ) { content() }
}

@Composable
private fun Divider() {
    HorizontalDivider(Modifier.padding(vertical = 4.dp, horizontal = 6.dp))
}

@Composable
private fun SelectableBox(
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val bg = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    @OptIn(ExperimentalFoundationApi::class)
    Box(
        Modifier
            .size(BUTTON)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
            .alpha(if (enabled) 1f else 0.35f),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun ToolButton(
    icon: ImageVector,
    description: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    SelectableBox(selected = selected, enabled = enabled, onClick = onClick) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun EraserButton(selected: Boolean, onClick: () -> Unit) {
    SelectableBox(selected = selected, onClick = onClick) {
        // Simple eraser glyph: a tilted block with a light tip.
        Row(Modifier.rotate(-40f)) {
            Box(Modifier.size(width = 9.dp, height = 12.dp).background(Color(0xFFE57373), RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp)))
            Box(Modifier.size(width = 13.dp, height = 12.dp).background(MaterialTheme.colorScheme.onSurface, RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp)))
        }
    }
}

@Composable
private fun SizeDot(size: Float, color: Color, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val dotDp = (size * PREVIEW_DP_PER_UNIT).coerceIn(2f, 30f).dp
    SelectableBox(selected = selected, onClick = onClick, onLongClick = onLongClick) {
        Box(Modifier.size(dotDp).clip(CircleShape).background(color))
    }
}

@Composable
private fun ColorSwatch(color: Color, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    SelectableBox(selected = selected, onClick = onClick, onLongClick = onLongClick) {
        Box(
            Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(color)
                .border(1.dp, Color.Black.copy(alpha = 0.15f), CircleShape),
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ColorDialog(initial: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var hex by remember { mutableStateOf("%06X".format(initial and 0xFFFFFF)) }
    val parsed = hex.trim().removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16)?.let { (0xFF000000 or it).toInt() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pen color") },
        text = {
            Column {
                FlowRow(maxItemsInEachRow = 4, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CanvasPrefs.PALETTE.forEach { c ->
                        Box(
                            Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(Color(c))
                                .border(if (c == parsed) 3.dp else 1.dp, Color.Black.copy(alpha = if (c == parsed) 0.8f else 0.15f), CircleShape)
                                .combinedClickable(onClick = { onPick(c) }),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = hex,
                    onValueChange = { hex = it.take(7) },
                    label = { Text("Hex (RRGGBB)") },
                    singleLine = true,
                    leadingIcon = { Box(Modifier.size(20.dp).clip(CircleShape).background(parsed?.let { Color(it) } ?: Color.Transparent)) },
                )
            }
        },
        confirmButton = { TextButton(enabled = parsed != null, onClick = { parsed?.let(onPick) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SizeDialog(initial: Float, color: Color, onDismiss: () -> Unit, onPick: (Float) -> Unit) {
    var value by remember { mutableFloatStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pen thickness: %.2f".format(value)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.height(64.dp), contentAlignment = Alignment.Center) {
                    val d = (value * PREVIEW_DP_PER_UNIT).dp
                    Box(Modifier.size(d).clip(CircleShape).background(color))
                }
                Slider(value = value, onValueChange = { value = (it * 4).toInt() / 4f }, valueRange = 0.5f..15f)
            }
        },
        confirmButton = { TextButton(onClick = { onPick(value) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
