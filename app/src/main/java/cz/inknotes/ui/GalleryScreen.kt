package cz.inknotes.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cz.inknotes.markdown.EmbedFormatter
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.FileNames
import cz.inknotes.vault.VaultEntry
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Message from a finished sketch session. [savedPath] is set whenever the sketch was saved. */
data class GalleryMessage(val text: String, val embedPath: String? = null, val savedPath: String? = null)

/** Grid of all sketches in the sketch folder. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    fs: VaultFs,
    prefs: AppPrefs,
    thumbnails: Thumbnails,
    message: GalleryMessage?,
    onMessageShown: () -> Unit,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
) {
    val context = LocalContext.current
    val inkDir = prefs.inkFolder
    val syncStatus by SyncManager.status.collectAsState()
    var entries by remember { mutableStateOf<List<VaultEntry>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var menuFor by remember { mutableStateOf<VaultEntry?>(null) }
    var renaming by remember { mutableStateOf<VaultEntry?>(null) }
    var deleting by remember { mutableStateOf<VaultEntry?>(null) }
    var appending by remember { mutableStateOf<VaultEntry?>(null) }
    val snackbar = remember { SnackbarHostState() }

    LifecycleResumeEffect(Unit) {
        reload++
        onPauseOrDispose { }
    }
    // Show files that a finished sync downloaded or deleted.
    LaunchedEffect(syncStatus.finishedAt) { if (syncStatus.finishedAt != 0L) reload++ }
    LaunchedEffect(reload) {
        entries = withContext(Dispatchers.IO) {
            runCatching { fs.cleanTempFiles(inkDir) }
            listSketches(fs, inkDir)
        }
    }
    LaunchedEffect(message) {
        val m = message ?: return@LaunchedEffect
        onMessageShown()
        val result = snackbar.showSnackbar(m.text, actionLabel = if (m.embedPath != null) "Copy embed link" else null, withDismissAction = true)
        if (result == SnackbarResult.ActionPerformed && m.embedPath != null) copyEmbed(context, m.embedPath)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Sketches")
                        Text(inkDir, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = { IconButton(onClick = { reload++ }) { Icon(Icons.Default.Refresh, "Refresh") } },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = onNew, icon = { Icon(Icons.Default.Add, null) }, text = { Text("New sketch") })
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val list = entries
        when {
            list == null -> Unit
            list.isEmpty() -> Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No sketches yet in $inkDir", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(220.dp),
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(12.dp, 12.dp, 12.dp, 96.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(list, key = { it.path }) { entry ->
                    Box {
                        SketchCard(fs, thumbnails, entry, onClick = { onOpen(entry.path) }, onLongClick = { menuFor = entry })
                        DropdownMenu(expanded = menuFor == entry, onDismissRequest = { menuFor = null }) {
                            DropdownMenuItem(text = { Text("Copy embed link") }, onClick = { menuFor = null; copyEmbed(context, entry.path) })
                            DropdownMenuItem(text = { Text("Append to note…") }, onClick = { menuFor = null; appending = entry })
                            if (SyncManager.isReady(context)) {
                                DropdownMenuItem(text = { Text("Sync now") }, onClick = {
                                    menuFor = null
                                    SyncManager.syncFiles(context, listOf(entry.path), manual = true)
                                })
                            }
                            DropdownMenuItem(text = { Text("Rename…") }, onClick = { menuFor = null; renaming = entry })
                            DropdownMenuItem(text = { Text("Delete…") }, onClick = { menuFor = null; deleting = entry })
                        }
                    }
                }
            }
        }
    }

    renaming?.let { entry ->
        RenameDialog(entry.name, ".svg", "Existing embeds keep pointing to the old name.", onDismiss = { renaming = null }) { newName ->
            val target = siblingPath(entry.path, newName)
            val error = runCatching { fs.rename(entry.path, target) }.exceptionOrNull()
            if (error != null) Toast.makeText(context, "Rename failed: ${error.message}", Toast.LENGTH_LONG).show()
            else if (SyncPrefs(context).autoAfterSave) SyncManager.syncFiles(context, listOf(entry.path, target))
            renaming = null
            reload++
        }
    }
    deleting?.let { entry ->
        ConfirmDeleteDialog(entry.name, "Notes that embed this sketch will show a broken image.", onDismiss = { deleting = null }) {
            runCatching { fs.delete(entry.path) }
                .onFailure { Toast.makeText(context, "Delete failed: ${it.message}", Toast.LENGTH_LONG).show() }
                .onSuccess { if (SyncPrefs(context).autoAfterSave) SyncManager.syncFiles(context, listOf(entry.path)) }
            deleting = null
            reload++
        }
    }
    appending?.let { entry -> AppendToNoteDialog(fs, entry.path, onDismiss = { appending = null }) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SketchCard(fs: VaultFs, thumbnails: Thumbnails, entry: VaultEntry, onClick: () -> Unit, onLongClick: () -> Unit) {
    val thumb by produceState<Bitmap?>(null, entry) {
        value = withContext(Dispatchers.IO) { runCatching { thumbnails.load(fs, entry) }.getOrNull() }
    }
    Card(Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(4f / 3f).background(Color.White)) {
            thumb?.let { Image(it.asImageBitmap(), entry.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            if (FileNames.isConflictCopy(entry.name)) ConflictBadge(Modifier.align(Alignment.TopEnd).padding(6.dp))
        }
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(entry.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodyMedium)
            Text(relativeTime(entry.stamp.mtime), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun ConflictBadge(modifier: Modifier = Modifier) {
    Text(
        "CONFLICT",
        modifier.background(MaterialTheme.colorScheme.error, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
    )
}

fun relativeTime(millis: Long): String =
    DateUtils.getRelativeTimeSpanString(millis, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

fun siblingPath(path: String, newName: String): String =
    path.substringBeforeLast('/', "").let { if (it.isEmpty()) newName else "$it/$newName" }

/** Rename with Windows-safe name validation. [extension] is kept fixed ("" for folders). */
@Composable
fun RenameDialog(currentName: String, extension: String, hint: String?, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var base by remember { mutableStateOf(currentName.removeSuffix(extension)) }
    val newName = base.trim() + extension
    val problem = FileNames.windowsProblem(base.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename") },
        text = {
            OutlinedTextField(
                value = base, onValueChange = { base = it }, singleLine = true,
                suffix = if (extension.isNotEmpty()) ({ Text(extension) }) else null,
                isError = problem != null, supportingText = { (problem ?: hint)?.let { Text(it) } },
            )
        },
        confirmButton = {
            TextButton(enabled = problem == null && newName != currentName, onClick = { onRename(newName) }) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ConfirmDeleteDialog(name: String, warning: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete $name?") },
        text = { Text(warning) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Copies `![](path)` with the path relative to the vault root. */
fun copyEmbed(context: Context, vaultPath: String) {
    val embed = EmbedFormatter.markdownImage(vaultPath)
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText("Markdown embed", embed))
    Toast.makeText(context, "Copied $embed", Toast.LENGTH_SHORT).show()
}
