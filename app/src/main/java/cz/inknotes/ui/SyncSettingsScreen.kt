package cz.inknotes.ui

import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import cz.inknotes.sync.NextcloudAccount
import cz.inknotes.sync.NextcloudApi
import cz.inknotes.sync.SyncManager
import cz.inknotes.sync.SyncPrefs
import cz.inknotes.sync.WebDavRemoteFs
import cz.inknotes.vault.VaultFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Nextcloud account, which server folder mirrors the vault, which folders sync, and when. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncSettingsScreen(fs: VaultFs, onChangeVault: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { SyncPrefs(context) }
    val scope = rememberCoroutineScope()
    val status by SyncManager.status.collectAsState()

    var account by remember { mutableStateOf(prefs.account) }
    var remoteFolder by remember { mutableStateOf(prefs.remoteFolder) }
    var folders by remember { mutableStateOf(prefs.syncedFolders) }
    var afterSave by remember { mutableStateOf(prefs.autoAfterSave) }
    var onResume by remember { mutableStateOf(prefs.autoOnResume) }
    var server by remember { mutableStateOf(prefs.server ?: suggestedServer()) }
    var loginState by remember { mutableStateOf<String?>(null) } // null = idle
    var loginError by remember { mutableStateOf<String?>(null) }
    var browsingRemote by remember { mutableStateOf(false) }
    var addingFolder by remember { mutableStateOf(false) }
    val vaultInsideNextcloud = fs.rootDescription.contains("/Android/media/com.nextcloud.client/")

    fun startLogin() {
        loginError = null
        loginState = "Opening the browser…"
        scope.launch {
            val result = runCatching {
                val base = NextcloudApi.normalizeServer(server)
                val client = NextcloudApi.plainClient()
                val flow = withContext(Dispatchers.IO) { NextcloudApi.startLogin(client, base) }
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(flow.loginUrl)))
                loginState = "Log in and grant access in the browser, then come back here."
                var creds: Triple<String, String, String>? = null
                val deadline = System.currentTimeMillis() + 20 * 60_000
                while (creds == null && loginState != null && System.currentTimeMillis() < deadline) {
                    delay(2000)
                    creds = withContext(Dispatchers.IO) { NextcloudApi.pollLogin(client, flow) }
                }
                val (srv, login, pass) = creds ?: return@runCatching null
                val userId = withContext(Dispatchers.IO) {
                    NextcloudApi.userId(NextcloudApi.authedClient(login, pass), srv)
                }
                NextcloudAccount(srv, login, pass, userId)
            }
            loginState = null
            result.onSuccess { acc ->
                if (acc != null) {
                    prefs.saveAccount(acc)
                    account = acc
                }
            }.onFailure { loginError = it.message ?: it.javaClass.simpleName }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Nextcloud sync") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (vaultInsideNextcloud) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Warning, null)
                            Spacer(Modifier.width(8.dp))
                            Text("The vault is inside the Nextcloud app's folder", style = MaterialTheme.typography.titleSmall)
                        }
                        Text(
                            "If both the Nextcloud app and InkNotes sync the same files they create duplicate " +
                                "conflict copies. Choose a separate folder (e.g. Internal storage/InkNotes) as the vault; " +
                                "the first sync downloads your notes into it.",
                        )
                        OutlinedButton(onClick = onChangeVault) { Text("Change vault folder…") }
                    }
                }
            }

            Section("Account")
            val acc = account
            if (acc == null) {
                OutlinedTextField(
                    value = server, onValueChange = { server = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Server address") }, placeholder = { Text("cloud.example.com") },
                    enabled = loginState == null,
                )
                if (loginState == null) {
                    Button(enabled = server.isNotBlank(), onClick = ::startLogin) { Text("Log in with browser") }
                    Text(
                        "You sign in on your Nextcloud's own page. InkNotes receives an app password (stored encrypted) " +
                            "that you can revoke in Nextcloud under Settings → Security.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(loginState!!, Modifier.weight(1f))
                        TextButton(onClick = { loginState = null }) { Text("Cancel") }
                    }
                }
                loginError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } else {
                Text("${acc.loginName} on ${acc.server.removePrefix("https://")}")
                TextButton(onClick = { prefs.disconnect(); account = null }) { Text("Log out") }
            }

            if (acc != null) {
                HorizontalDivider()
                Section("Server folder")
                Text(
                    "The server folder whose contents mirror the vault.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(remoteFolder?.let { "/$it" } ?: "Not chosen yet", Modifier.weight(1f))
                    OutlinedButton(onClick = { browsingRemote = true }) { Text("Choose…") }
                }

                HorizontalDivider()
                Section("Synced folders in the vault")
                folders.sorted().forEach { f ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(if (f.isEmpty()) "Entire vault" else f, Modifier.weight(1f))
                        IconButton(onClick = { folders = folders - f; prefs.syncedFolders = folders }) {
                            Icon(Icons.Default.Close, "Stop syncing $f")
                        }
                    }
                }
                if (folders.isEmpty()) Text("Nothing is synced.", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { addingFolder = true }) { Text("Add folder…") }

                HorizontalDivider()
                Section("Automatic sync")
                SwitchRow2("After saving a sketch", afterSave) { afterSave = it; prefs.autoAfterSave = it }
                SwitchRow2("When InkNotes opens or comes back", onResume) { onResume = it; prefs.autoOnResume = it }

                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = prefs.isReady && !status.running && folders.isNotEmpty(), onClick = { SyncManager.syncAll(context, manual = true) }) {
                        Text("Sync now")
                    }
                    Spacer(Modifier.width(16.dp))
                    SyncStatusText(status)
                }
            }
        }
    }

    if (browsingRemote) {
        val a = account!!
        val remote = remember(a) { WebDavRemoteFs(NextcloudApi.authedClient(a.loginName, a.appPassword), NextcloudApi.davUrl(a.server, a.userId, "")) }
        FolderBrowserDialog(
            title = "Server folder",
            start = remoteFolder ?: "",
            list = { dir -> remote.list(dir).filter { it.isDirectory && !it.name.startsWith('.') }.map { it.path } },
            onDismiss = { browsingRemote = false },
            onSelect = { chosen ->
                prefs.remoteFolder = chosen
                remoteFolder = chosen
                browsingRemote = false
            },
        )
    }
    if (addingFolder) {
        FolderBrowserDialog(
            title = "Vault folder to sync",
            start = "",
            list = { dir -> fs.list(dir).filter { it.isDirectory && !it.name.startsWith('.') }.map { it.path } },
            onDismiss = { addingFolder = false },
            onSelect = { chosen ->
                // The whole vault replaces individual folders; a subfolder of a synced folder is redundant.
                folders = when {
                    chosen.isEmpty() -> setOf("")
                    folders.any { it.isEmpty() || chosen.startsWith("$it/") || chosen == it } -> folders
                    else -> folders.filterNot { it.startsWith("$chosen/") }.toSet() + chosen
                }
                prefs.syncedFolders = folders
                addingFolder = false
            },
        )
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun SwitchRow2(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun SyncStatusText(status: SyncManager.Status) {
    val text = when {
        status.running -> status.progress ?: "Syncing…"
        status.error != null -> status.error
        status.lastResult != null -> "${status.lastResult} · " + android.text.format.DateUtils.getRelativeTimeSpanString(
            status.finishedAt, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS,
        )
        else -> "Not synced yet"
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (status.error != null && !status.running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
    )
}

/** Browses folders (vault-relative or server-relative paths) and returns the chosen one. */
@Composable
fun FolderBrowserDialog(
    title: String,
    start: String,
    list: (String) -> List<String>,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var dir by remember { mutableStateOf(start) }
    var children by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(dir) {
        children = null
        val r = withContext(Dispatchers.IO) { runCatching { list(dir).sortedBy { it.lowercase() } } }
        children = r.getOrElse { emptyList() }
        error = r.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(enabled = dir.isNotEmpty(), onClick = { dir = dir.substringBeforeLast('/', "") }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Up")
                    }
                    Text("/$dir", style = MaterialTheme.typography.bodyMedium)
                }
                HorizontalDivider()
                when (val c = children) {
                    null -> CircularProgressIndicator(Modifier.padding(16.dp).size(24.dp))
                    else -> LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(c) { path ->
                            Row(
                                Modifier.fillMaxWidth().clickable { dir = path }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Default.Folder, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Text(path.substringAfterLast('/'))
                            }
                        }
                        if (c.isEmpty()) item { Text(error ?: "No subfolders", Modifier.padding(vertical = 12.dp), color = Color.Gray) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSelect(dir) }) { Text(if (dir.isEmpty()) "Select top level" else "Select this folder") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Pre-fills the server from the Nextcloud app's account folders (`user@server`), if present. */
private fun suggestedServer(): String {
    val root = File(Environment.getExternalStorageDirectory(), "Android/media/com.nextcloud.client/nextcloud")
    return root.listFiles()?.firstOrNull { it.isDirectory && it.name.contains('@') }?.name?.substringAfterLast('@') ?: ""
}
