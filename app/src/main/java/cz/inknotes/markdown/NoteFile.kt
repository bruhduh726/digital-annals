package cz.inknotes.markdown

import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.FileStamp
import cz.inknotes.vault.VaultFs

/**
 * One Markdown note on disk: loads it for editing (`\n` line endings), remembers its stamp and
 * format, and saves without overwriting changes that arrived via sync. Call off the main thread.
 */
class NoteFile(private val fs: VaultFs, path: String) {
    var path: String = path
        private set
    var stamp: FileStamp? = null
        private set
    private var format = TextCodec.Format()
    private val store = DocumentStore(fs)

    /** Text as last loaded or saved, to tell whether the editor has unsaved changes. */
    var savedText: String = ""
        private set

    fun load(): String {
        val stampBefore = fs.stat(path)
        val (text, fmt) = TextCodec.decode(fs.readBytes(path))
        stamp = stampBefore
        format = fmt
        savedText = text
        return text
    }

    fun changedExternally(): Boolean = fs.stat(path) != stamp

    fun save(text: String): DocumentStore.SaveResult {
        val result = store.save(path, stamp, TextCodec.encode(text, format))
        path = result.path
        stamp = result.stamp
        savedText = text
        return result
    }

    companion object {
        /** Creates a new note with a title heading; fails if the file exists. */
        fun create(fs: VaultFs, path: String): String {
            require(!fs.exists(path)) { "${path.substringAfterLast('/')} already exists" }
            val title = path.substringAfterLast('/').removeSuffix(".md")
            val text = "# $title\n\n"
            fs.writeAtomic(path, text.toByteArray(Charsets.UTF_8))
            return text
        }
    }
}
