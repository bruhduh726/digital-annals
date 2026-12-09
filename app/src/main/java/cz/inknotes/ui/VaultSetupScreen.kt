package cz.inknotes.ui

import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cz.inknotes.vault.FileNames
import cz.inknotes.vault.FileVaultFs
import cz.inknotes.vault.VaultSelfTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Grants "All files access", then picks the vault folder and verifies read/write access. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultSetupScreen(currentVault: String?, onVaultChosen: (String) -> Unit, onCancel: (() -> Unit)?) {
    val context = LocalContext.current
    var hasAccess by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleResumeEffect(Unit) {
        hasAccess = Environment.isExternalStorageManager()
        onPauseOrDispose { }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (currentVault == null) "Welcome to Digital Annals" else "Choose vault folder") },
                navigationIcon = {
                    if (onCancel != null) IconButton(onClick = onCancel) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (!hasAccess) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(
                        "Digital Annals keeps everything as ordinary files in one vault folder and can sync it with Nextcloud. " +
                            "To read and write there quickly it needs \"All files access\". " +
                            "It only ever touches the vault folder you pick next.",
                    )
                    Button(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")),
                        )
                    }) { Text("Grant all files access") }
                }
            } else {
                FolderPicker(startPath = currentVault, onChosen = onVaultChosen)
            }
        }
    }
}

private val STORAGE_ROOT: File = Environment.getExternalStorageDirectory()
/** Suggested vault: a plain folder that only this app syncs (the app's former name if that folder exists). */
private val DEFAULT_VAULT: File
    get() = File(STORAGE_ROOT, "InkNotes").takeIf { it.isDirectory && !File(STORAGE_ROOT, "Digital Annals").exists() }
        ?: File(STORAGE_ROOT, "Digital Annals")

@Composable
private fun FolderPicker(startPath: String?, onChosen: (String) -> Unit) {
    val start = remember {
        startPath?.let(::File)?.takeIf { it.isDirectory }
            ?: STORAGE_ROOT
    }
    var dir by remember { mutableStateOf(start) }
    var subdirs by remember { mutableStateOf(emptyList<File>()) }
    var refresh by remember { mutableStateOf(0) }
    var newFolder by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<List<VaultSelfTest.Step>?>(null) }
    var testing by remember { mutableStateOf(false) }

    LaunchedEffect(dir, refresh) {
        subdirs = withContext(Dispatchers.IO) {
            dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith('.') }?.sortedBy { it.name.lowercase() }.orEmpty()
        }
    }
    LaunchedEffect(testing) {
        if (testing) {
            testResult = withContext(Dispatchers.IO) { VaultSelfTest.run(FileVaultFs(dir)) }
            testing = false
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = dir.canonicalPath != STORAGE_ROOT.canonicalPath, onClick = { dir.parentFile?.let { dir = it } }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Parent folder")
            }
            Text(
                dir.path.removePrefix(STORAGE_ROOT.path).ifEmpty { "/" }.let { "Internal storage$it" },
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.StartEllipsis,
            )
            IconButton(onClick = { newFolder = "" }) { Icon(Icons.Default.CreateNewFolder, "New folder") }
        }
        if (dir.canonicalPath == STORAGE_ROOT.canonicalPath) {
            TextButton(
                onClick = { val v = DEFAULT_VAULT; v.mkdirs(); dir = v; refresh++ },
                modifier = Modifier.padding(horizontal = 8.dp),
            ) { val v = DEFAULT_VAULT; Text(if (v.isDirectory) "Open ${v.name} folder" else "Create ${v.name} folder") }
        }
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f)) {
            items(subdirs, key = { it.path }) { f ->
                Row(
                    Modifier.fillMaxWidth().clickable { dir = f }.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                    Text(f.name)
                }
            }
            if (subdirs.isEmpty()) item { Text("No subfolders", Modifier.padding(16.dp), color = Color.Gray) }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
            Button(enabled = !testing, onClick = { testing = true }) { Text(if (testing) "Checking…" else "Use this folder") }
        }
    }

    newFolder?.let { name ->
        val problem = if (name.isBlank()) null else FileNames.windowsProblem(name)
        AlertDialog(
            onDismissRequest = { newFolder = null },
            title = { Text("New folder") },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { newFolder = it }, singleLine = true,
                    isError = problem != null, supportingText = { problem?.let { Text(it) } },
                )
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank() && problem == null, onClick = {
                    File(dir, name.trim()).mkdirs()
                    newFolder = null
                    refresh++
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { newFolder = null }) { Text("Cancel") } },
        )
    }

    testResult?.let { steps ->
        val ok = steps.all { it.ok }
        AlertDialog(
            onDismissRequest = { testResult = null },
            title = { Text(if (ok) "Folder works" else "Problem with this folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(dir.path, style = MaterialTheme.typography.bodySmall)
                    steps.forEach { s ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (s.ok) Icons.Default.CheckCircle else Icons.Default.Error, null,
                                tint = if (s.ok) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(s.name + (s.error?.let { ": $it" } ?: ""))
                        }
                    }
                }
            },
            confirmButton = {
                if (ok) TextButton(onClick = { testResult = null; onChosen(dir.path) }) { Text("Use as vault") }
                else TextButton(onClick = { testResult = null }) { Text("Pick another") }
            },
            dismissButton = { if (ok) TextButton(onClick = { testResult = null }) { Text("Cancel") } },
        )
    }
}
