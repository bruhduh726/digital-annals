package cz.inknotes.vault

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** File naming rules. Names must stay valid on Windows because the vault syncs there. */
object FileNames {

    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private const val FORBIDDEN = "<>:\"/\\|?*"
    private val reservedNames = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }

    fun timestamp(time: LocalDateTime): String = time.format(stampFormat)

    fun sketchName(time: LocalDateTime) = "ink-${timestamp(time)}.svg"

    /** `dir/name.ext` -> `dir/name (conflict 20261014-130501).ext` */
    fun conflictPath(path: String, time: LocalDateTime): String {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        val newName = "$base (conflict ${timestamp(time)})$ext"
        return if (dir.isEmpty()) newName else "$dir/$newName"
    }

    /** Appends ` (2)`, ` (3)`… before the extension until [exists] is false. */
    fun unique(path: String, exists: (String) -> Boolean): String {
        if (!exists(path)) return path
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 2
        while (true) {
            val candidate = (if (dir.isEmpty()) "" else "$dir/") + "$base ($i)$ext"
            if (!exists(candidate)) return candidate
            i++
        }
    }

    /** Null if [name] is a valid Windows file name, otherwise a short reason. */
    fun windowsProblem(name: String): String? {
        if (name.isBlank()) return "Name is empty"
        name.firstOrNull { it in FORBIDDEN || it.code < 32 }?.let { return "Character '$it' is not allowed" }
        if (name.endsWith('.') || name.endsWith(' ')) return "Name cannot end with a dot or space"
        if (name.substringBefore('.').uppercase() in reservedNames) return "'${name.substringBefore('.')}' is reserved on Windows"
        if (name.length > 200) return "Name is too long"
        return null
    }

    /** Conflict copies made by Nextcloud clients or by InkNotes itself. */
    fun isConflictCopy(name: String): Boolean =
        name.contains("_conflict-") || name.contains("(conflicted copy") || name.contains(" (conflict ")
}
