package cz.inknotes.sync

/**
 * A file or folder on the server. [path] is relative to the synced remote root, forward slashes.
 * A folder's ETag changes whenever anything below it changes (Nextcloud propagates them upwards).
 */
@kotlinx.serialization.Serializable
data class RemoteEntry(
    val path: String,
    val isDirectory: Boolean,
    val etag: String,
    val size: Long,
    /** Last modified, epoch milliseconds (0 if unknown); only for display. */
    val modified: Long = 0L,
) {
    val name: String get() = path.substringAfterLast('/')
}

/** Server-side file operations needed by [SyncEngine]; implemented over WebDAV by [WebDavRemoteFs]. */
interface RemoteFs {
    /** Direct children of [dir] ("" = remote root). Throws [RemoteNotFoundException] if missing. */
    fun list(dir: String): List<RemoteEntry>

    /** Null if nothing exists at [path]. */
    fun stat(path: String): RemoteEntry?

    /** Returns the content and its ETag. */
    fun download(path: String): Pair<ByteArray, String>

    /**
     * Uploads and returns the new ETag.
     * @param ifMatch only overwrite if the server version still has this ETag
     * @param mustNotExist only create, never overwrite
     * @throws PreconditionFailedException if a condition does not hold
     */
    fun upload(path: String, bytes: ByteArray, ifMatch: String? = null, mustNotExist: Boolean = false): String

    /** Deletes; a missing file is not an error. */
    fun delete(path: String, ifMatch: String? = null)

    /** Creates [dir] and its missing parents. */
    fun mkdirs(dir: String)
}

open class RemoteException(message: String, cause: Throwable? = null) : Exception(message, cause)
class RemoteNotFoundException(path: String) : RemoteException("Not found on server: $path")
class PreconditionFailedException(path: String) : RemoteException("$path changed on the server during sync")
class AuthException : RemoteException("Nextcloud rejected the login. Log in again in Sync settings.")
