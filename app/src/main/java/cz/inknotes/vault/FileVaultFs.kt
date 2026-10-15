package cz.inknotes.vault

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** [VaultFs] on plain java.io (requires "All files access" on Android). */
class FileVaultFs(root: File) : VaultFs {

    private val root: File = root.canonicalFile
    private val rootPrefix = this.root.path + File.separator

    override val rootDescription: String get() = root.path

    /** Resolves a vault-relative path, refusing anything that escapes the vault. */
    fun resolve(path: String): File {
        val clean = path.trim('/')
        val file = if (clean.isEmpty()) root else File(root, clean.replace('/', File.separatorChar))
        val canonical = file.canonicalFile
        if (canonical != root && !canonical.path.startsWith(rootPrefix)) {
            throw VaultAccessException("Path outside the vault: $path")
        }
        return canonical
    }

    private fun relative(file: File): String =
        file.canonicalFile.path.removePrefix(rootPrefix).replace(File.separatorChar, '/')

    override fun list(dir: String): List<VaultEntry> {
        val files = resolve(dir).listFiles() ?: return emptyList()
        return files.map { f ->
            VaultEntry(relative(f), f.isDirectory, FileStamp(f.lastModified(), if (f.isDirectory) 0 else f.length()))
        }
    }

    override fun localFile(path: String): File = resolve(path)

    override fun stat(path: String): FileStamp? {
        val f = resolve(path)
        return if (f.isFile) FileStamp(f.lastModified(), f.length()) else null
    }

    override fun readBytes(path: String): ByteArray = resolve(path).readBytes()

    override fun sha256(path: String): String = resolve(path).inputStream().use { FileVersion.sha256(it) }

    override fun writeAtomic(path: String, write: (java.io.OutputStream) -> Unit) {
        val target = resolve(path)
        val dir = target.parentFile ?: throw IOException("No parent folder for $path")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create folder ${dir.path}")
        val temp = File(dir, VaultFs.tempNameFor(target.name))
        try {
            FileOutputStream(temp).use { file ->
                val buffered = java.io.BufferedOutputStream(file, 64 * 1024)
                // Writers (e.g. PdfBox) may close the stream; the file must stay open for fsync.
                write(object : java.io.FilterOutputStream(buffered) {
                    override fun write(b: ByteArray, off: Int, len: Int) = buffered.write(b, off, len)
                    override fun close() = flush()
                })
                buffered.flush()
                file.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Throwable) { // also OutOfMemoryError: never leave a half-written temp file
            temp.delete()
            throw e
        }
    }

    override fun rename(from: String, to: String) {
        val src = resolve(from)
        val dst = resolve(to)
        if (dst.exists()) throw IOException("${dst.name} already exists")
        dst.parentFile?.mkdirs()
        Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    override fun delete(path: String) {
        val f = resolve(path)
        if (f == root) throw VaultAccessException("Refusing to delete the vault itself")
        if (f.exists() && !f.delete()) throw IOException("Cannot delete ${f.name}")
    }

    override fun mkdirs(dir: String) {
        val f = resolve(dir)
        if (!f.isDirectory && !f.mkdirs()) throw IOException("Cannot create folder $dir")
    }

    override fun cleanTempFiles(dir: String): Int {
        val files = resolve(dir).listFiles() ?: return 0
        return files.count { it.isFile && VaultFs.isTempName(it.name) && it.delete() }
    }
}
