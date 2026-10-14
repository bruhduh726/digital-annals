package cz.inknotes.sync

import cz.inknotes.vault.FileStamp
import cz.inknotes.vault.FileVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** What a file looked like on both sides after it was last synced. */
@Serializable
data class SyncedFile(
    val mtime: Long,
    val size: Long,
    val etag: String,
    /** SHA-256 of the content, to tell a real local edit from a reset modified time. */
    val hash: String? = null,
) {
    val localStamp: FileStamp get() = FileStamp(mtime, size)

    companion object {
        fun of(stamp: FileStamp, etag: String, bytes: ByteArray) = SyncedFile(stamp.mtime, stamp.size, etag, FileVersion.sha256(bytes))
    }
}

@Serializable
data class SyncState(val files: MutableMap<String, SyncedFile> = sortedMapOf())

interface SyncStateStore {
    fun load(): SyncState
    fun save(state: SyncState)
}

class MemorySyncStateStore(private var state: SyncState = SyncState()) : SyncStateStore {
    override fun load() = SyncState(state.files.toSortedMap())
    override fun save(state: SyncState) {
        this.state = SyncState(state.files.toSortedMap())
    }
}

/** JSON file in app-private storage (never in the vault, so it is not synced itself). */
class FileSyncStateStore(private val file: File) : SyncStateStore {
    private val json = Json { ignoreUnknownKeys = true }

    override fun load(): SyncState =
        if (!file.exists()) SyncState()
        else runCatching { json.decodeFromString(SyncState.serializer(), file.readText()) }
            .map { SyncState(it.files.toSortedMap()) }
            .getOrElse { SyncState() }

    override fun save(state: SyncState) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json.encodeToString(SyncState.serializer(), state))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
