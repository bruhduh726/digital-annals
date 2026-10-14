package cz.inknotes.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cz.inknotes.markdown.EmbedFormatter
import cz.inknotes.markdown.HeadingParser
import cz.inknotes.markdown.MdInserter
import cz.inknotes.markdown.NoteFile
import cz.inknotes.markdown.RelativePath
import cz.inknotes.sync.SyncEngine
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.vault.VaultEntry
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Grid of sketches for "Insert existing sketch". */
@Composable
fun SketchPickerDialog(fs: VaultFs, inkDir: String, thumbnails: Thumbnails, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var entries by remember { mutableStateOf<List<VaultEntry>?>(null) }
    LaunchedEffect(Unit) {
        entries = withContext(Dispatchers.IO) { listSketches(fs, inkDir) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Insert sketch") },
        text = {
            val list = entries
            when {
                list == null -> Unit
                list.isEmpty() -> Text("No sketches in $inkDir yet.")
                else -> LazyVerticalGrid(
                    GridCells.Adaptive(180.dp),
                    Modifier.heightIn(max = 520.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(list, key = { it.path }) { e -> SketchCard(fs, thumbnails, e, onClick = { onPick(e.path) }, onLongClick = {}) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** All Markdown files (optionally also PDFs) in the vault (hidden folders skipped), most recently modified first. */
fun listNotes(fs: VaultFs, limit: Int = 2000, includePdf: Boolean = false): List<VaultEntry> {
    val out = ArrayList<VaultEntry>()
    fun walk(dir: String) {
        if (out.size >= limit) return
        val entries = runCatching { fs.list(dir) }.getOrElse { return }
        for (e in entries) {
            if (SyncEngine.isIgnored(e.path)) continue
            if (e.isDirectory) walk(e.path) else if (e.name.endsWith(".md", ignoreCase = true) || (includePdf && isPdf(e.name))) out += e
        }
    }
    walk("")
    return out.sortedByDescending { it.stamp.mtime }
}

fun listSketches(fs: VaultFs, inkDir: String): List<VaultEntry> =
    runCatching { fs.list(inkDir) }.getOrElse { emptyList() }
        .filter { !it.isDirectory && it.name.endsWith(".svg", ignoreCase = true) && !VaultFs.isTempName(it.name) }
        .sortedByDescending { it.stamp.mtime }

/**
 * "Append to note…" for people who edit notes elsewhere: pick a note, then a heading, and the
 * sketch embed is appended as its own paragraph at the end of that section.
 */
@Composable
fun AppendToNoteDialog(fs: VaultFs, sketchPath: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notes by remember { mutableStateOf<List<VaultEntry>?>(null) }
    var filter by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    var headings by remember { mutableStateOf<List<HeadingParser.Heading>?>(null) }

    LaunchedEffect(Unit) { notes = withContext(Dispatchers.IO) { listNotes(fs) } }
    LaunchedEffect(note) {
        val n = note ?: return@LaunchedEffect
        headings = withContext(Dispatchers.IO) { runCatching { HeadingParser.parse(NoteFile(fs, n).load()) }.getOrElse { emptyList() } }
    }

    fun append(heading: HeadingParser.Heading?) {
        val n = note ?: return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val file = NoteFile(fs, n)
                    val text = file.load()
                    val embed = EmbedFormatter.markdownImage(RelativePath.relative(n, sketchPath))
                    file.save(MdInserter.appendToSection(text, heading, embed).text)
                }
            }
            result.onSuccess {
                Toast.makeText(context, "Added to ${n.substringAfterLast('/')}", Toast.LENGTH_SHORT).show()
                if (SyncPrefs(context).autoAfterSave) SyncManager.syncFiles(context, listOf(it.path))
            }.onFailure { Toast.makeText(context, "Failed: ${it.message}", Toast.LENGTH_LONG).show() }
            onDismiss()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (note == null) "Append to note" else "Where in ${note!!.substringAfterLast('/')}?") },
        text = {
            Column {
                if (note == null) {
                    OutlinedTextField(filter, { filter = it }, singleLine = true, placeholder = { Text("Filter notes") }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    val shown = notes.orEmpty().filter { filter.isBlank() || it.path.contains(filter.trim(), ignoreCase = true) }.take(200)
                    LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        items(shown, key = { it.path }) { e ->
                            PickerRow(Icons.AutoMirrored.Filled.Notes, e.name.removeSuffix(".md"), e.path.substringBeforeLast('/', "")) { note = e.path }
                        }
                    }
                } else {
                    LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        item { PickerRow(Icons.Default.Tag, "End of the note", null) { append(null) } }
                        items(headings.orEmpty()) { h ->
                            PickerRow(Icons.Default.Tag, "  ".repeat(h.level - 1) + h.title.ifEmpty { "(untitled)" }, "Heading ${h.level}") { append(h) }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { if (note != null) note = null else onDismiss() }) { Text(if (note != null) "Back" else "Cancel") } },
    )
}

@Composable
private fun PickerRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, subtitle: String?, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title)
            if (!subtitle.isNullOrEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Color.Gray)
        }
    }
}
