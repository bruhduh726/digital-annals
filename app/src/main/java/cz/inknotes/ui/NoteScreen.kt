package cz.inknotes.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plain-text Markdown editor with a rendered preview. Its main job: put sketches into notes,
 * either a new one drawn right now or an existing one, at the cursor.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoteScreen(
    fs: VaultFs,
    state: NoteEditorState,
    prefs: AppPrefs,
    thumbnails: Thumbnails,
    onBack: () -> Unit,
    onNewSketch: () -> Unit,
    onOpenSketch: (String) -> Unit,
    onOpenNote: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var monospace by remember { mutableStateOf(prefs.editorMonospace) }
    var insertMenu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var pickingSketch by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var matchIndex by remember { mutableIntStateOf(0) }
    var leaving by remember { mutableStateOf(false) }
    val editorFocus = remember { FocusRequester() }
    val images = remember(fs) { NoteImages(fs) }

    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    /** Saves; then optionally syncs the note. Reports conflicts. */
    suspend fun saveNote(sync: Boolean): Boolean {
        val result = runCatching { state.save() }
        result.exceptionOrNull()?.let { toast("Saving failed: ${it.message}"); return false }
        val r = result.getOrNull()
        if (r is DocumentStore.SaveResult.SavedAsConflict) {
            toast("${r.originalPath.substringAfterLast('/')} changed on another device. Your version was saved as ${r.path.substringAfterLast('/')}.")
        }
        if (r != null && sync && SyncPrefs(context).autoAfterSave) SyncManager.syncFiles(context, listOf(r.path))
        return true
    }

    fun leave(then: () -> Unit) {
        if (leaving) return
        leaving = true
        scope.launch {
            if (saveNote(sync = true)) then() else leaving = false
        }
    }

    LaunchedEffect(state) {
        if (!state.loaded) runCatching { state.load() }.onFailure {
            toast("Cannot open note: ${it.message}")
            onBack()
        }
    }
    // Quiet autosave a few seconds after typing stops (synced when leaving or pausing).
    LaunchedEffect(state.value.text) {
        if (!state.dirty) return@LaunchedEffect
        delay(AUTOSAVE_DELAY_MS)
        saveNote(sync = false)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { scope.launch { saveNote(sync = true) } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch { if (state.reloadIfChangedExternally()) toast("Reloaded: the note changed on another device") }
    }
    BackHandler { if (finding) finding = false else leave(onBack) }

    val matches = remember(state.value.text, query) { MarkdownHighlight.findAll(state.value.text, query) }
    fun goToMatch(i: Int) {
        if (matches.isEmpty()) return
        matchIndex = Math.floorMod(i, matches.size)
        val start = matches[matchIndex]
        state.select(start, start + query.length)
        runCatching { editorFocus.requestFocus() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = { leave(onBack) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = {
                    Column {
                        Text(state.path.substringAfterLast('/').removeSuffix(".md"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            (state.path.substringBeforeLast('/', "").ifEmpty { "vault" }) + if (state.dirty) " · unsaved" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    SingleChoiceSegmentedButtonRow(Modifier.padding(end = 8.dp)) {
                        SegmentedButton(
                            selected = !state.preview, onClick = { state.preview = false },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                        ) { Text("Edit") }
                        SegmentedButton(
                            selected = state.preview, onClick = { state.preview = true; finding = false },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                        ) { Text("Preview") }
                    }
                    Box {
                        IconButton(onClick = { insertMenu = true }) { Icon(Icons.Default.Draw, "Insert sketch") }
                        DropdownMenu(expanded = insertMenu, onDismissRequest = { insertMenu = false }) {
                            DropdownMenuItem(text = { Text("New sketch here") }, onClick = {
                                insertMenu = false
                                state.preview = false
                                leave(onNewSketch)
                            })
                            DropdownMenuItem(text = { Text("Insert existing sketch…") }, onClick = {
                                insertMenu = false
                                pickingSketch = true
                            })
                        }
                    }
                    if (!state.preview) {
                        IconButton(onClick = { finding = !finding }) { Icon(Icons.Default.Search, "Find in note") }
                        IconButton(enabled = state.canUndo, onClick = state::undo) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
                        IconButton(enabled = state.canRedo, onClick = state::redo) { Icon(Icons.AutoMirrored.Filled.Redo, "Redo") }
                    }
                    Box {
                        IconButton(onClick = { moreMenu = true }) { Icon(Icons.Default.MoreVert, "More") }
                        DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                            DropdownMenuItem(
                                text = { Text(if (monospace) "Proportional font" else "Monospace font") },
                                onClick = { monospace = !monospace; prefs.editorMonospace = monospace; moreMenu = false },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
            if (!state.loaded) return@Column
            if (state.preview) {
                MarkdownPreview(
                    images = images,
                    notePath = state.path,
                    markdown = state.value.text,
                    scroll = state.previewScroll,
                    onScrollSaved = { state.previewScroll = it },
                    onOpen = { target ->
                        when {
                            target.endsWith(".svg", ignoreCase = true) -> leave { onOpenSketch(target) }
                            target.endsWith(".md", ignoreCase = true) ->
                                if (fs.exists(target)) leave { onOpenNote(target) } else toast("Note not found: $target")
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                if (finding) {
                    FindBar(
                        query = query,
                        count = matches.size,
                        index = matchIndex,
                        onQuery = { query = it; matchIndex = 0 },
                        onNext = { goToMatch(matchIndex + 1) },
                        onPrevious = { goToMatch(matchIndex - 1) },
                        onClose = { finding = false; query = "" },
                    )
                    HorizontalDivider()
                }
                BasicTextField(
                    value = state.value,
                    onValueChange = state::onValueChange,
                    modifier = Modifier.fillMaxSize().focusRequester(editorFocus).padding(horizontal = 32.dp, vertical = 16.dp),
                    textStyle = TextStyle(
                        fontSize = 17.sp,
                        lineHeight = 26.sp,
                        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    visualTransformation = MarkdownHighlight(if (finding) query else "", matchIndex),
                )
            }
        }
    }

    if (pickingSketch) {
        SketchPickerDialog(
            fs = fs,
            inkDir = prefs.inkFolder,
            thumbnails = thumbnails,
            onDismiss = { pickingSketch = false },
            onPick = { path ->
                pickingSketch = false
                state.preview = false
                state.insertSketch(path)
            },
        )
    }
}

@Composable
private fun FindBar(
    query: String,
    count: Int,
    index: Int,
    onQuery: (String) -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = query, onValueChange = onQuery, singleLine = true,
            placeholder = { Text("Find in note") }, modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Text(if (query.isEmpty()) "" else if (count == 0) "No matches" else "${index + 1} / $count")
        IconButton(enabled = count > 0, onClick = onPrevious) { Icon(Icons.Default.KeyboardArrowUp, "Previous match") }
        IconButton(enabled = count > 0, onClick = onNext) { Icon(Icons.Default.KeyboardArrowDown, "Next match") }
        IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close find") }
    }
}

private const val AUTOSAVE_DELAY_MS = 3000L
