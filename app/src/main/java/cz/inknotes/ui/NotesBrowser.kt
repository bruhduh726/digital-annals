package cz.inknotes.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.alpha
import cz.inknotes.sync.BrowserItem
import cz.inknotes.sync.BrowserListing
import cz.inknotes.sync.FileKinds
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cz.inknotes.markdown.NoteFile
import cz.inknotes.pdf.NotebookFactory
import cz.inknotes.sync.SyncEngine
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.FileNames
import cz.inknotes.vault.VaultEntry
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The whole Nextcloud, folder by folder: what is on this device merged with the server's listing
 * (the last one is cached for offline use). Notes, notebooks and sketches only on the server are
 * marked and downloaded when opened; other files are grayed out and never downloaded. Also search
 * by name (files on this device), recent notes, create/rename/move/delete.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun NotesBrowser(
    fs: VaultFs,
    prefs: AppPrefs,
    dir: String,
    onDirChange: (String) -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenSketch: (String) -> Unit,
) {
    val context = LocalContext.current
    val syncStatus by SyncManager.status.collectAsState()
    var entries by remember { mutableStateOf<List<BrowserItem>?>(null) }
    var serverProblem by remember { mutableStateOf<String?>(null) }
    var allNotes by remember { mutableStateOf<List<VaultEntry>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var menuFor by remember { mutableStateOf<VaultEntry?>(null) }
    var renaming by remember { mutableStateOf<VaultEntry?>(null) }
    var deleting by remember { mutableStateOf<VaultEntry?>(null) }
    var moving by remember { mutableStateOf<VaultEntry?>(null) }
    var creating by remember { mutableStateOf<Boolean?>(null) } // true = note, false = folder

    LifecycleResumeEffect(Unit) {
        reload++
        onPauseOrDispose { }
    }
    LaunchedEffect(syncStatus.finishedAt) { if (syncStatus.finishedAt != 0L) reload++ }
    LaunchedEffect(dir) { entries = null }
    LaunchedEffect(dir, reload) {
        withContext(Dispatchers.IO) {
            val cache = SyncManager.listingCache(context)
            val tracked = runCatching { SyncManager.trackedPaths(context) }.getOrDefault(emptySet())
            fun local() = runCatching { fs.list(dir) }.getOrElse { emptyList() }
            entries = BrowserListing.merge(local(), cache?.load(dir), tracked)
            val fresh = runCatching { SyncManager.listRemote(context, dir) }
            fresh.getOrNull()?.let { listing ->
                runCatching { cache?.save(dir, listing) }
                entries = BrowserListing.merge(local(), listing, tracked)
            }
            serverProblem = fresh.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        }
    }
    LaunchedEffect(searching, reload) {
        if (searching) allNotes = withContext(Dispatchers.IO) { listNotes(fs, includePdf = true) }
    }
    BackHandler(enabled = searching || dir.isNotEmpty()) {
        if (searching) { searching = false; query = "" } else onDirChange(dir.substringBeforeLast('/', ""))
    }

    fun syncChanged(vararg paths: String) {
        if (SyncPrefs(context).autoAfterSave) SyncManager.syncFiles(context, paths.toList())
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    if (dir.isNotEmpty() && !searching) {
                        IconButton(onClick = { onDirChange(dir.substringBeforeLast('/', "")) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Parent folder") }
                    }
                },
                title = {
                    if (searching) {
                        OutlinedTextField(
                            query, { query = it }, singleLine = true, placeholder = { Text("Search note names") },
                            modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                        )
                    } else {
                        Column {
                            Text(if (dir.isEmpty()) "Notes" else dir.substringAfterLast('/'))
                            Text(
                                if (dir.isEmpty()) "Nextcloud" else dir,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    if (searching) {
                        IconButton(onClick = { searching = false; query = "" }) { Icon(Icons.Default.Close, "Close search") }
                    } else {
                        IconButton(onClick = { searching = true }) { Icon(Icons.Default.Search, "Search") }
                        IconButton(onClick = { creating = false }) { Icon(Icons.Default.CreateNewFolder, "New folder") }
                        IconButton(onClick = { reload++ }) { Icon(Icons.Default.Refresh, "Refresh") }
                    }
                },
            )
        },
        floatingActionButton = {
            if (!searching) ExtendedFloatingActionButton(onClick = { creating = true }, icon = { Icon(Icons.Default.Add, null) }, text = { Text("New note") })
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
            if (searching) {
                val q = query.trim()
                val hits = allNotes.orEmpty().filter { q.isNotEmpty() && it.name.contains(q, ignoreCase = true) }.take(200)
                items(hits, key = { "s:" + it.path }) { e ->
                    EntryRow(noteIcon(e.name), displayName(e.name), e.path.substringBeforeLast('/', "").ifEmpty { "vault" } + " · " + relativeTime(e.stamp.mtime), FileNames.isConflictCopy(e.name), onClick = { onOpenNote(e.path) })
                }
                if (q.isNotEmpty() && allNotes != null && hits.isEmpty()) item { Hint("No notes named like \"$q\"") }
                return@LazyColumn
            }
            if (dir.isEmpty()) {
                val recent = prefs.recentNotes.filter { runCatching { fs.exists(it) }.getOrDefault(false) }.take(5)
                if (recent.isNotEmpty()) {
                    item { SectionLabel("Recent") }
                    items(recent, key = { "r:$it" }) { p ->
                        EntryRow(Icons.Default.History, displayName(p.substringAfterLast('/')), p.substringBeforeLast('/', "").ifEmpty { "vault" }, false, onClick = { onOpenNote(p) })
                    }
                    item { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
                }
            }
            serverProblem?.let { item { Hint("Server not reachable ($it); showing the last known listing.") } }
            val list = entries.orEmpty()
            items(list, key = { it.path }) { item ->
                val e = item.local
                Box {
                    EntryRow(
                        icon = when {
                            item.isDirectory -> Icons.Default.Folder
                            item.editable -> noteIcon(item.name)
                            else -> Icons.AutoMirrored.Filled.InsertDriveFile
                        },
                        title = if (item.isDirectory || !item.editable) item.name else displayName(item.name),
                        subtitle = if (item.isDirectory) null else item.modified.takeIf { it > 0 }?.let(::relativeTime),
                        conflict = FileNames.isConflictCopy(item.name),
                        enabled = item.editable,
                        cloud = item.cloudOnly && !item.isDirectory && item.editable,
                        onClick = {
                            when {
                                item.isDirectory -> onDirChange(item.path)
                                !item.editable -> Toast.makeText(context, "Digital Annals can't open this kind of file", Toast.LENGTH_SHORT).show()
                                FileKinds.isSvg(item.name) -> onOpenSketch(item.path)
                                else -> onOpenNote(item.path)
                            }
                        },
                        onLongClick = e?.let { { menuFor = it } },
                    )
                    if (e != null) DropdownMenu(expanded = menuFor == e, onDismissRequest = { menuFor = null }) {
                        // A folder that is also on the server may hold files not on this device, which a
                        // rename here would leave behind; inside an offline folder everything is here.
                        if (!e.isDirectory || item.remote == null || inOfflineFolder(context, e.path)) {
                            DropdownMenuItem(text = { Text("Rename…") }, onClick = { menuFor = null; renaming = e })
                        }
                        if (!e.isDirectory) {
                            DropdownMenuItem(text = { Text("Move to folder…") }, onClick = { menuFor = null; moving = e })
                        }
                        DropdownMenuItem(text = { Text("Delete…") }, onClick = { menuFor = null; deleting = e })
                    }
                }
            }
            if (entries != null && list.isEmpty()) item { Hint("No notes or folders here yet") }
        }
    }

    when (creating) {
        false -> NewNameDialog(title = "New folder", extension = "", onDismiss = { creating = null }) { name ->
            val path = if (dir.isEmpty()) name else "$dir/$name"
            creating = null
            runCatching { fs.mkdirs(path) }
                .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                .onSuccess {
                    SyncManager.createRemoteFolder(context, path)
                    onDirChange(path)
                }
        }
        true -> NewNoteDialog(onDismiss = { creating = null }) { name, notebook ->
            val path = if (dir.isEmpty()) name else "$dir/$name"
            creating = null
            runCatching {
                if (notebook == null) NoteFile.create(fs, path)
                else {
                    require(!fs.exists(path)) { "${name} already exists" }
                    fs.writeAtomic(path, NotebookFactory.create(notebook))
                }
            }.onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                .onSuccess { syncChanged(path); onOpenNote(path) }
        }
        null -> Unit
    }
    renaming?.let { e ->
        RenameDialog(
            e.name, if (e.isDirectory) "" else "." + e.name.substringAfterLast('.'),
            if (e.isDirectory) "Notes inside move with it; links to them from other notes keep the old path." else "Links from other notes keep pointing to the old name.",
            onDismiss = { renaming = null },
        ) { newName ->
            val target = siblingPath(e.path, newName)
            runCatching { fs.rename(e.path, target) }
                .onFailure { Toast.makeText(context, "Rename failed: ${it.message}", Toast.LENGTH_LONG).show() }
                .onSuccess {
                    if (e.isDirectory) {
                        if (SyncPrefs(context).autoAfterSave) SyncManager.syncAll(context, manual = false)
                    } else {
                        prefs.replaceRecentNote(e.path, target)
                        syncChanged(e.path, target)
                    }
                }
            renaming = null
            reload++
        }
    }
    moving?.let { e ->
        FolderBrowserDialog(
            title = "Move \"${displayName(e.name)}\" to",
            start = e.path.substringBeforeLast('/', ""),
            list = { d ->
                val server = runCatching { SyncManager.listRemote(context, d) }.getOrNull().orEmpty()
                (fs.list(d).filter { it.isDirectory }.map { it.path } + server.filter { it.isDirectory }.map { it.path })
                    .filter { !SyncEngine.isIgnored(it) }.distinct()
            },
            onDismiss = { moving = null },
            onSelect = { chosen ->
                val target = if (chosen.isEmpty()) e.name else "$chosen/${e.name}"
                if (target != e.path) {
                    runCatching { fs.rename(e.path, target) }
                        .onFailure { Toast.makeText(context, "Move failed: ${it.message}", Toast.LENGTH_LONG).show() }
                        .onSuccess {
                            prefs.replaceRecentNote(e.path, target)
                            syncChanged(e.path, target)
                        }
                    reload++
                }
                moving = null
            },
        )
    }
    deleting?.let { e ->
        ConfirmDeleteDialog(
            e.name,
            if (e.isDirectory) "Only empty folders can be deleted." else "The note is deleted here and, after syncing, on the server.",
            onDismiss = { deleting = null },
        ) {
            runCatching { fs.delete(e.path) }
                .onFailure { Toast.makeText(context, if (e.isDirectory) "The folder is not empty" else "Delete failed: ${it.message}", Toast.LENGTH_LONG).show() }
                .onSuccess {
                    if (!e.isDirectory) {
                        prefs.replaceRecentNote(e.path, null)
                        syncChanged(e.path)
                    }
                }
            deleting = null
            reload++
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    conflict: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    /** False for files the app can't open: shown grayed out. */
    enabled: Boolean = true,
    /** Only on the server; downloaded when opened. */
    cloud: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .alpha(if (enabled) 1f else 0.4f).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) }
        }
        if (conflict) ConflictBadge()
        if (cloud) Icon(Icons.Outlined.CloudDownload, "Not on this tablet yet", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Strictly inside a folder kept completely on this device. */
private fun inOfflineFolder(context: android.content.Context, path: String) =
    SyncPrefs(context).offlineFolders.any { it.isEmpty() || path.startsWith("$it/") }

@Composable
private fun SectionLabel(text: String) {
    Text(text, Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Hint(text: String) {
    Text(text, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun NewNameDialog(title: String, extension: String, onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var base by remember { mutableStateOf("") }
    val problem = if (base.isBlank()) null else FileNames.windowsProblem(base.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = base, onValueChange = { base = it }, singleLine = true,
                suffix = if (extension.isNotEmpty()) ({ Text(extension) }) else null,
                isError = problem != null, supportingText = { problem?.let { Text(it) } },
            )
        },
        confirmButton = {
            TextButton(enabled = base.isNotBlank() && problem == null, onClick = { onCreate(base.trim() + extension) }) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

fun isPdf(name: String) = name.endsWith(".pdf", ignoreCase = true)

private fun displayName(name: String) = if (isPdf(name)) name.removeSuffix(".pdf").removeSuffix(".PDF") else name.removeSuffix(".md")

private fun noteIcon(name: String): ImageVector = if (isPdf(name)) Icons.AutoMirrored.Filled.MenuBook else Icons.AutoMirrored.Filled.Notes

/** Markdown note or handwritten notebook (a PDF with a dot, line or square grid). */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun NewNoteDialog(onDismiss: () -> Unit, onCreate: (name: String, notebook: NotebookFactory.Spec?) -> Unit) {
    var base by remember { mutableStateOf("") }
    var notebook by remember { mutableStateOf(false) }
    var style by remember { mutableStateOf(NotebookFactory.Style.DOTS) }
    var spacing by remember { mutableStateOf(5f) }
    val problem = if (base.isBlank()) null else FileNames.windowsProblem(base.trim())
    val extension = if (notebook) ".pdf" else ".md"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New note") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SingleChoiceSegmentedButtonRow {
                    SegmentedButton(selected = !notebook, onClick = { notebook = false }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Markdown") }
                    SegmentedButton(selected = notebook, onClick = { notebook = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("Handwritten") }
                }
                OutlinedTextField(
                    value = base, onValueChange = { base = it }, singleLine = true, label = { Text("Name") },
                    suffix = { Text(extension) }, isError = problem != null, supportingText = { problem?.let { Text(it) } },
                )
                if (notebook) {
                    Text("Paper", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NotebookFactory.Style.entries.forEach { s ->
                            FilterChip(selected = style == s, onClick = { style = s }, label = { Text(s.name.lowercase().replaceFirstChar { it.uppercase() }) })
                        }
                    }
                    Text("Spacing", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(3f, 5f, 7f, 10f).forEach { mm ->
                            FilterChip(
                                selected = spacing == mm, enabled = style != NotebookFactory.Style.BLANK,
                                onClick = { spacing = mm }, label = { Text("${mm.toInt()} mm") },
                            )
                        }
                    }
                    Text("A4 portrait. Add pages while writing.", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = base.isNotBlank() && problem == null, onClick = {
                onCreate(base.trim() + extension, if (notebook) NotebookFactory.Spec(pages = 1, style = style, spacingMm = spacing) else null)
            }) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
