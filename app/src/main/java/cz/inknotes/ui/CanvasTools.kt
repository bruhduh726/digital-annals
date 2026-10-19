package cz.inknotes.ui

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.HighlightAlt
import androidx.compose.material.icons.filled.HorizontalRule
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import cz.inknotes.canvas.BackgroundStyle
import cz.inknotes.canvas.InkCanvasView
import cz.inknotes.canvas.InkCanvasView.Tool
import cz.inknotes.canvas.PageBackground

/**
 * Pen, colour and tool state shared by every drawing screen (sketches, notebooks), persisted in
 * [CanvasPrefs]. Pen sizes are in sketch units and converted to each canvas's units.
 */
class CanvasToolsState(context: Context) {
    val prefs = CanvasPrefs(context)
    val colors = mutableStateListOf<Int>().apply { addAll(prefs.loadColors()) }
    val sizes = mutableStateListOf<Float>().apply { addAll(prefs.loadSizes()) }
    var colorIndex by mutableIntStateOf(prefs.colorIndex.coerceIn(0, colors.lastIndex))
    var sizeIndex by mutableIntStateOf(prefs.sizeIndex.coerceIn(0, sizes.lastIndex))
    var tool by mutableStateOf(Tool.PEN)
    var prediction by mutableStateOf(prefs.usePrediction)
    var holdToStraighten by mutableStateOf(prefs.holdToStraighten)
    var locked by mutableStateOf(prefs.locked)
    var canUndo by mutableStateOf(false)
    var canRedo by mutableStateOf(false)
    var selectionCount by mutableIntStateOf(0)
    var expanded by mutableStateOf(true)
    var editingColor by mutableStateOf<Int?>(null)
    var editingSize by mutableStateOf<Int?>(null)
    var editingEraserSize by mutableStateOf(false)
    var editingSelectionColor by mutableStateOf(false)
    var eraserRadiusPx by mutableFloatStateOf(prefs.eraserRadiusPx)
    var showSettings by mutableStateOf(false)
    var saveState by mutableStateOf(SaveState.SAVED)
    /** Incremented on every stroke change; drives autosave. */
    var editCount by mutableIntStateOf(0)

    /** Hooks the canvas callbacks; [onEdited] fires for every stroke change (mark unsaved). */
    fun bind(v: InkCanvasView, onEdited: () -> Unit) {
        v.onHistoryChanged = { u, r ->
            canUndo = u; canRedo = r
            editCount++
            if (saveState != SaveState.SAVING) saveState = SaveState.UNSAVED
            onEdited()
        }
        v.onSelectionChanged = { selectionCount = it }
        v.onImagesChanged = {
            editCount++
            if (saveState != SaveState.SAVING) saveState = SaveState.UNSAVED
            onEdited()
        }
        // Touching the page with a finger (not drawing) gets the toolbar out of the way.
        v.onBackgroundTap = { expanded = false }
    }

    /** Pushes the current tool settings into the canvas (call from AndroidView's update). */
    fun apply(v: InkCanvasView) {
        v.tool = tool
        v.penColor = colors[colorIndex]
        v.penSize = sizes[sizeIndex] * v.penUnitScale
        v.usePrediction = prediction
        v.holdToStraighten = holdToStraighten
        v.locked = locked
        v.eraserRadiusPx = eraserRadiusPx
    }

    fun pickEraserRadius(r: Float) {
        eraserRadiusPx = r.coerceIn(CanvasPrefs.MIN_ERASER_RADIUS_PX, CanvasPrefs.MAX_ERASER_RADIUS_PX)
        prefs.eraserRadiusPx = eraserRadiusPx
    }

    // Picking a color or width restyles a selection, and switches from the eraser back to the pen.
    private fun drawingTool() {
        if (tool == Tool.ERASER) tool = Tool.PEN
    }

    fun pickSize(i: Int, canvas: InkCanvasView?) {
        sizeIndex = i; prefs.sizeIndex = i
        canvas?.let { it.resizeSelection(sizes[i] * it.penUnitScale) }
        drawingTool()
    }

    fun pickColor(i: Int, canvas: InkCanvasView?) {
        colorIndex = i; prefs.colorIndex = i
        canvas?.recolorSelection(colors[i])
        drawingTool()
    }
}

/**
 * Floating toolbar, selection bar and pen dialogs over a canvas.
 * @param pageBackground sketch grid setting, or null when the page carries its own (PDF)
 * @param clearLabel text for the "clear" action in the settings dialog
 */
@Composable
fun BoxScope.CanvasTools(
    state: CanvasToolsState,
    canvas: InkCanvasView?,
    closing: Boolean,
    onDone: () -> Unit,
    onSave: () -> Unit,
    onClear: () -> Unit,
    clearLabel: String,
    pageBackground: PageBackground? = null,
    onPageBackground: (PageBackground) -> Unit = {},
    /** Shows the "insert image" button (notebooks only; null hides it, e.g. for sketches). */
    onInsertImage: (() -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.align(Alignment.CenterStart).padding(start = 6.dp),
        shape = RoundedCornerShape(14.dp),
        tonalElevation = 3.dp,
        shadowElevation = 4.dp,
    ) {
        if (!state.expanded) {
            ToolButton(Icons.Default.Menu, "Show toolbar", onClick = { state.expanded = true })
        } else {
            Column(
                Modifier.width(TOOLBAR_WIDTH).verticalScroll(rememberScrollState()).padding(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Section {
                    ToolButton(Icons.Default.Check, "Done (save and close)", enabled = !closing, onClick = onDone)
                    SaveButton(state.saveState, onClick = onSave)
                }
                Section {
                    ToolButton(Icons.Default.Edit, "Pen", selected = state.tool == Tool.PEN, onClick = { state.tool = Tool.PEN })
                    EraserButton(
                        selected = state.tool == Tool.ERASER,
                        onClick = { state.tool = Tool.ERASER },
                        onLongClick = { state.editingEraserSize = true },
                    )
                    ToolButton(Icons.Default.HorizontalRule, "Straight line", selected = state.tool == Tool.LINE, onClick = { state.tool = Tool.LINE })
                    ToolButton(Icons.Default.HighlightAlt, "Lasso select", selected = state.tool == Tool.SELECT, onClick = { state.tool = Tool.SELECT })
                    ToolButton(Icons.AutoMirrored.Filled.Undo, "Undo", enabled = state.canUndo, onClick = { canvas?.undo() })
                    ToolButton(Icons.AutoMirrored.Filled.Redo, "Redo", enabled = state.canRedo, onClick = { canvas?.redo() })
                    onInsertImage?.let { ToolButton(Icons.Default.Image, "Insert image", onClick = it) }
                }
                Divider()
                Section {
                    state.sizes.forEachIndexed { i, size ->
                        SizeDot(
                            size = size,
                            color = Color(state.colors[state.colorIndex]),
                            selected = i == state.sizeIndex && state.tool != Tool.ERASER,
                            onClick = { state.pickSize(i, canvas) },
                            onLongClick = { state.editingSize = i },
                        )
                    }
                }
                Divider()
                Section {
                    state.colors.forEachIndexed { i, c ->
                        ColorSwatch(
                            color = Color(c),
                            selected = i == state.colorIndex,
                            onClick = { state.pickColor(i, canvas) },
                            onLongClick = { state.editingColor = i },
                        )
                    }
                }
                Divider()
                Section {
                    ToolButton(
                        if (state.locked) Icons.Default.Lock else Icons.Default.LockOpen,
                        if (state.locked) "Unlock page position" else "Lock page position",
                        selected = state.locked,
                        onClick = { state.locked = !state.locked; state.prefs.locked = state.locked },
                    )
                    ToolButton(Icons.Default.GridOn, "Page and pen settings", onClick = { state.showSettings = true })
                    ToolButton(Icons.Default.ChevronLeft, "Hide toolbar", onClick = { state.expanded = false })
                }
            }
        }
    }

    if (state.selectionCount > 0) {
        Surface(
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
            shape = RoundedCornerShape(22.dp),
            tonalElevation = 3.dp,
            shadowElevation = 4.dp,
        ) {
            Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (state.selectionCount == 1) "1 stroke selected" else "${state.selectionCount} strokes selected",
                    style = MaterialTheme.typography.labelLarge,
                )
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { canvas?.copySelection() }) { Text("Copy") }
                TextButton(onClick = { state.editingSelectionColor = true }) { Text("Color") }
                TextButton(onClick = { canvas?.deleteSelection() }) { Text("Delete") }
                TextButton(onClick = { canvas?.clearSelection() }) { Text("Done") }
            }
        }
    }

    if (state.editingSelectionColor) {
        ColorDialog(
            initial = state.colors[state.colorIndex],
            onDismiss = { state.editingSelectionColor = false },
            onPick = { picked ->
                canvas?.recolorSelection(picked)
                state.editingSelectionColor = false
            },
        )
    }

    state.editingColor?.let { slot ->
        ColorDialog(
            initial = state.colors[slot],
            onDismiss = { state.editingColor = null },
            onPick = { picked ->
                state.colors[slot] = picked
                state.prefs.save(state.colors, state.sizes)
                state.colorIndex = slot; state.prefs.colorIndex = slot
                state.editingColor = null
            },
        )
    }
    state.editingSize?.let { slot ->
        SizeDialog(
            initial = state.sizes[slot],
            color = Color(state.colors[state.colorIndex]),
            onDismiss = { state.editingSize = null },
            onPick = { picked ->
                state.sizes[slot] = picked
                state.prefs.save(state.colors, state.sizes)
                state.sizeIndex = slot; state.prefs.sizeIndex = slot
                state.editingSize = null
            },
        )
    }
    if (state.editingEraserSize) {
        EraserSizeDialog(
            initial = state.eraserRadiusPx,
            onDismiss = { state.editingEraserSize = false },
            onPick = { picked -> state.pickEraserRadius(picked); state.editingEraserSize = false },
        )
    }
    if (state.showSettings) {
        SettingsDialog(
            background = pageBackground,
            holdToStraighten = state.holdToStraighten,
            prediction = state.prediction,
            clearLabel = clearLabel,
            onBackground = onPageBackground,
            onHoldToStraighten = { state.holdToStraighten = it; state.prefs.holdToStraighten = it },
            onPrediction = { state.prediction = it; state.prefs.usePrediction = it },
            onClear = { onClear(); state.showSettings = false },
            onDismiss = { state.showSettings = false },
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SettingsDialog(
    background: PageBackground?,
    holdToStraighten: Boolean,
    prediction: Boolean,
    clearLabel: String,
    onBackground: (PageBackground) -> Unit,
    onHoldToStraighten: (Boolean) -> Unit,
    onPrediction: (Boolean) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (background != null) "Page and pen" else "Pen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (background != null) {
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
                }
                SwitchRow("Hold pen still to straighten line", holdToStraighten, onHoldToStraighten)
                SwitchRow("Motion prediction", prediction, onPrediction)
                HorizontalDivider()
                TextButton(onClick = onClear) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(8.dp))
                    Text(clearLabel, color = MaterialTheme.colorScheme.error)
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

/** Toolbar preview size of one sketch unit (roughly its on-screen size at fit width). */
private const val PREVIEW_DP_PER_UNIT = 1.4f

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Section(content: @Composable () -> Unit) {
    FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, maxItemsInEachRow = 2) { content() }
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
fun ToolButton(icon: ImageVector, description: String, selected: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    SelectableBox(selected = selected, enabled = enabled, onClick = onClick) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(22.dp))
    }
}

/** Save without leaving the page; shows whether everything is saved. */
@Composable
private fun SaveButton(state: SaveState, onClick: () -> Unit) {
    val description = when (state) {
        SaveState.SAVED -> "Saved"
        SaveState.UNSAVED -> "Save (unsaved changes)"
        SaveState.SAVING -> "Saving"
        SaveState.FAILED -> "Saving failed: tap to try again"
    }
    SelectableBox(selected = false, enabled = state != SaveState.SAVING, onClick = onClick) {
        when (state) {
            SaveState.SAVING -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else -> Box {
                Icon(
                    Icons.Default.Save, contentDescription = description, modifier = Modifier.size(22.dp),
                    tint = when (state) {
                        SaveState.SAVED -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                        SaveState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
                if (state != SaveState.SAVED) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape)
                            .background(if (state == SaveState.FAILED) MaterialTheme.colorScheme.error else Color(0xFFF57C00)),
                    )
                }
            }
        }
    }
}

@Composable
private fun EraserButton(selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    SelectableBox(selected = selected, onClick = onClick, onLongClick = onLongClick) {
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
        Box(Modifier.size(26.dp).clip(CircleShape).background(color).border(1.dp, Color.Black.copy(alpha = 0.15f), CircleShape))
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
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
                OutlinedTextField(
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
                    Box(Modifier.size((value * PREVIEW_DP_PER_UNIT).dp).clip(CircleShape).background(color))
                }
                Slider(value = value, onValueChange = { value = (it * 4).toInt() / 4f }, valueRange = 0.5f..15f)
            }
        },
        confirmButton = { TextButton(onClick = { onPick(value) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Eraser size is in screen pixels (constant on screen regardless of zoom), unlike pen thickness. */
@Composable
private fun EraserSizeDialog(initial: Float, onDismiss: () -> Unit, onPick: (Float) -> Unit) {
    var value by remember { mutableFloatStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Eraser size") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.height((2 * CanvasPrefs.MAX_ERASER_RADIUS_PX + 16f).dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size((value * 2).dp)
                            .border(2.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), CircleShape),
                    )
                }
                Slider(
                    value = value,
                    onValueChange = { value = it },
                    valueRange = CanvasPrefs.MIN_ERASER_RADIUS_PX..CanvasPrefs.MAX_ERASER_RADIUS_PX,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onPick(value) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
