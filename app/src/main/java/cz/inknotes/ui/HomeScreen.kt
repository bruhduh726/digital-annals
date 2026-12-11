package cz.inknotes.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.SyncProblem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cz.inknotes.sync.SyncManager
import cz.inknotes.vault.FileNames
import cz.inknotes.vault.VaultFs

enum class HomeTab { NOTES, SKETCHES }

/** Side rail with Notes and Sketches, plus sync and settings shared by both. */
@Composable
fun HomeScreen(
    fs: VaultFs,
    prefs: AppPrefs,
    thumbnails: Thumbnails,
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    notesDir: String,
    onNotesDir: (String) -> Unit,
    message: GalleryMessage?,
    onMessageShown: () -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenSketch: (String) -> Unit,
    onNewSketch: () -> Unit,
    onChangeVault: () -> Unit,
    onOpenSync: () -> Unit,
) {
    val context = LocalContext.current
    val status by SyncManager.status.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    val syncReady = remember(status) { SyncManager.isReady(context) }

    Row(Modifier.fillMaxSize()) {
        NavigationRail {
            Spacer(Modifier.height(8.dp))
            NavigationRailItem(
                selected = tab == HomeTab.NOTES, onClick = { onTab(HomeTab.NOTES) },
                icon = { Icon(Icons.AutoMirrored.Filled.Notes, null) }, label = { Text("Notes") },
            )
            NavigationRailItem(
                selected = tab == HomeTab.SKETCHES, onClick = { onTab(HomeTab.SKETCHES) },
                icon = { Icon(Icons.Default.Draw, null) }, label = { Text("Sketches") },
            )
            Spacer(Modifier.weight(1f))
            NavigationRailItem(
                selected = false,
                enabled = !status.running,
                onClick = { if (syncReady) SyncManager.syncAll(context, manual = true) else onOpenSync() },
                icon = {
                    if (status.running) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    else Icon(if (status.error != null) Icons.Default.SyncProblem else Icons.Default.Sync, "Sync now")
                },
                label = { Text(syncLabel(status, syncReady), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall) },
            )
            NavigationRailItem(
                selected = false, onClick = { showSettings = true },
                icon = { Icon(Icons.Default.Settings, null) }, label = { Text("Settings") },
            )
            Spacer(Modifier.height(8.dp))
        }
        VerticalDivider()
        Column(Modifier.weight(1f)) {
            if (syncReady && status.error != null && !status.running) {
                Text(
                    status.error!!,
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                )
            }
            when (tab) {
                HomeTab.NOTES -> NotesBrowser(fs, prefs, notesDir, onNotesDir, onOpenNote, onOpenSketch)
                HomeTab.SKETCHES -> GalleryScreen(fs, prefs, thumbnails, message, onMessageShown, onOpenSketch, onNewSketch)
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            prefs, fs.rootDescription,
            onDismiss = { showSettings = false },
            onChangeVault = { showSettings = false; onChangeVault() },
            onOpenSync = { showSettings = false; onOpenSync() },
        )
    }
    status.pendingDeletion?.let { paths ->
        AlertDialog(
            onDismissRequest = { SyncManager.dismissPendingDeletion() },
            title = { Text("Delete ${paths.size} files?") },
            text = {
                Column {
                    Text("Sync stopped because it would delete these files (they were deleted on one side):")
                    Spacer(Modifier.height(8.dp))
                    paths.take(12).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                    if (paths.size > 12) Text("… and ${paths.size - 12} more", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { SyncManager.syncAll(context, manual = true, allowMassDeletion = true) }) {
                    Text("Delete and sync", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { SyncManager.dismissPendingDeletion() }) { Text("Not now") } },
        )
    }
}

private fun syncLabel(status: SyncManager.Status, ready: Boolean): String = when {
    !ready -> "Set up\nsync"
    status.running -> "Syncing"
    status.error != null -> "Sync\nproblem"
    status.finishedAt == 0L -> "Sync"
    else -> "Synced\n" + DateUtils.getRelativeTimeSpanString(
        status.finishedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE,
    )
}

@Composable
private fun SettingsDialog(
    prefs: AppPrefs,
    vaultPath: String,
    onDismiss: () -> Unit,
    onChangeVault: () -> Unit,
    onOpenSync: () -> Unit,
) {
    var options by remember { mutableStateOf(prefs.svgOptions) }
    var inkFolder by remember { mutableStateOf(prefs.inkFolder) }
    val folderProblem = inkFolder.split('/').filter { it.isNotEmpty() }.firstNotNullOfOrNull { FileNames.windowsProblem(it) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Vault", style = MaterialTheme.typography.labelLarge)
                Text(vaultPath, style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton(onClick = onChangeVault) { Text("Change vault folder…") }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onOpenSync) { Text("Nextcloud sync…") }
                }
                var showPc by remember { mutableStateOf(false) }
                TextButton(onClick = { showPc = true }) { Text("Show on PC over Wi-Fi…") }
                if (showPc) ShowOnPcDialog(onDismiss = { showPc = false })
                OutlinedTextField(
                    value = inkFolder, onValueChange = { inkFolder = it }, singleLine = true,
                    label = { Text("Sketch folder (in Nextcloud)") }, isError = folderProblem != null,
                    supportingText = { folderProblem?.let { Text(it) } },
                )
                HorizontalDivider()
                Text("Saved SVG", style = MaterialTheme.typography.labelLarge)
                SettingSwitch("White background (for dark viewers)", options.whiteBackground) { options = options.copy(whiteBackground = it) }
                SettingSwitch("Include dot grid", options.dots) { options = options.copy(dots = it) }
                Text("Applies the next time a sketch is saved.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = folderProblem == null && inkFolder.isNotBlank(), onClick = {
                prefs.svgOptions = options
                prefs.inkFolder = inkFolder
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
