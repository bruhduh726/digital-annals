package cz.inknotes.sync

import cz.inknotes.vault.VaultEntry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** One row of the notes browser: a file or folder on this device, on the server, or both. */
data class BrowserItem(val path: String, val isDirectory: Boolean, val local: VaultEntry?, val remote: RemoteEntry?) {
    val name: String get() = path.substringAfterLast('/')

    /** Only on the server; opening it downloads it. */
    val cloudOnly: Boolean get() = local == null

    /** Something the app can open and edit (everything else is shown grayed out and never downloaded). */
    val editable: Boolean get() = isDirectory || FileKinds.isEditable(name, onDevice = local != null)

    val modified: Long get() = local?.stamp?.mtime ?: remote?.modified ?: 0L
}

object FileKinds {
    fun isMarkdown(name: String) = name.endsWith(".md", ignoreCase = true)
    fun isPdf(name: String) = name.endsWith(".pdf", ignoreCase = true)
    fun isSvg(name: String) = name.endsWith(".svg", ignoreCase = true)

    /**
     * Markdown notes, PDFs and InkNotes sketches. A sketch on the server is recognised by the name
     * InkNotes gives it (`ink-….svg`), as other SVGs cannot be edited; one already on this device
     * is offered anyway (opening checks its content).
     */
    fun isEditable(name: String, onDevice: Boolean) =
        isMarkdown(name) || isPdf(name) || (isSvg(name) && (onDevice || name.startsWith("ink-")))
}

object BrowserListing {
    /**
     * Merges a local folder listing with the server's ([remote] null = unknown, e.g. offline and
     * never listed). A server file that the sync state knows ([tracked]) but that is gone here was
     * deleted or moved on this device and is waiting for the next sync, so it is not shown.
     */
    fun merge(local: List<VaultEntry>, remote: List<RemoteEntry>?, tracked: Set<String>): List<BrowserItem> {
        val items = LinkedHashMap<String, BrowserItem>()
        for (e in local) {
            if (SyncEngine.isIgnored(e.path)) continue
            items[e.path] = BrowserItem(e.path, e.isDirectory, e, null)
        }
        for (r in remote.orEmpty()) {
            if (SyncEngine.isIgnored(r.path)) continue
            val existing = items[r.path]
            when {
                existing != null -> if (existing.isDirectory == r.isDirectory) items[r.path] = existing.copy(remote = r)
                !r.isDirectory && r.path in tracked -> Unit
                else -> items[r.path] = BrowserItem(r.path, r.isDirectory, null, r)
            }
        }
        return items.values.sortedWith(compareBy<BrowserItem> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }
}

/** The last server listing of each folder, in app-private storage. */
class ListingCache(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(RemoteEntry.serializer())

    fun load(folder: String): List<RemoteEntry>? = fileFor(folder).takeIf { it.isFile }?.let { f ->
        runCatching { json.decodeFromString(serializer, f.readText()) }.getOrNull()
    }

    fun save(folder: String, entries: List<RemoteEntry>) {
        dir.mkdirs()
        val target = fileFor(folder)
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(json.encodeToString(serializer, entries))
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun fileFor(folder: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(folder.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }
}
