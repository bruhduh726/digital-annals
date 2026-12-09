package cz.inknotes.ui

import androidx.ink.strokes.Stroke
import cz.inknotes.canvas.BackgroundStyle
import cz.inknotes.canvas.InkConvert
import cz.inknotes.canvas.PageBackground
import cz.inknotes.svg.SketchData
import cz.inknotes.svg.SvgOptions
import cz.inknotes.svg.SvgReader
import cz.inknotes.svg.SvgWriter
import cz.inknotes.vault.DocumentStore
import cz.inknotes.vault.FileNames
import cz.inknotes.vault.FileVersion
import cz.inknotes.vault.Recovery
import cz.inknotes.vault.VaultFs
import java.time.LocalDateTime
import kotlinx.coroutines.sync.Mutex

/**
 * One sketch being edited: where it lives, the file version when it was opened (to detect sync
 * changes), and load/save. Call from a background thread; saves must not run concurrently.
 */
class SketchSession(
    private val fs: VaultFs,
    private val inkDir: String,
    /** Vault-relative path, or null for a sketch that has not been saved yet. */
    path: String?,
) {
    var path: String? = path
        private set
    var version: FileVersion? = null
        private set

    /** Unsaved local edits. Set on the main thread, read by saves. */
    @Volatile
    var dirty = false

    /** Serializes load and save. */
    val lock = Mutex()

    private val store = DocumentStore(fs)

    class Loaded(val strokes: List<Stroke>, val background: PageBackground)

    class NotEditableException(message: String) : Exception(message)

    fun load(): Loaded {
        val p = path ?: return Loaded(emptyList(), PageBackground())
        val stampBefore = fs.stat(p)
        val bytes = fs.readBytes(p)
        val text = String(bytes, Charsets.UTF_8)
        val data = SvgReader.read(text)
            ?: throw NotEditableException("${p.substringAfterLast('/')} was not made by Digital Annals and has no editable strokes.")
        version = stampBefore?.let { FileVersion.of(it, bytes) }
        return Loaded(data.strokes.map(InkConvert::fromModel), backgroundOf(data))
    }

    /** True if the file changed or vanished since it was opened or saved here. */
    fun changedExternally(): Boolean {
        val p = path ?: return false
        return store.changedSince(p, version)
    }

    /** Returns null when there was nothing to save (a new, empty sketch). */
    fun save(strokes: List<Stroke>, background: PageBackground, options: SvgOptions): DocumentStore.SaveResult? {
        if (path == null && strokes.isEmpty()) return null
        val target = path ?: FileNames.unique("$inkDir/${FileNames.sketchName(LocalDateTime.now())}") { fs.exists(it) }
        val data = SketchData(
            background = background.style.name.lowercase(),
            backgroundSpacingMm = background.spacingMm,
            strokes = strokes.map(InkConvert::toModel),
        )
        val svg = SvgWriter.write(data, strokes.map(InkConvert::outlines), options)
        val result = store.save(target, version, svg.toByteArray(Charsets.UTF_8))
        // After a conflict, keep editing the conflict copy so the synced version stays untouched.
        path = result.path
        version = result.version
        return result
    }

    /** Key of this sketch's rescue copy. */
    val recoveryKey: String get() = path ?: Recovery.NEW_SKETCH

    fun rescue(strokes: List<Stroke>): List<Recovery.PageStroke> = strokes.map { Recovery.PageStroke(0, InkConvert.toModel(it)) }

    /** Canvas strokes for the rescued strokes that [current] does not contain yet. */
    fun restorable(copy: Recovery.Copy, current: List<Stroke>): List<Stroke> =
        Recovery.missing(copy.strokes, rescue(current).map(Recovery::key)).map { InkConvert.fromModel(it.stroke) }

    private fun backgroundOf(data: SketchData) = PageBackground(
        style = BackgroundStyle.entries.firstOrNull { it.name.equals(data.background, ignoreCase = true) }
            ?: BackgroundStyle.DOTS,
        spacingMm = data.backgroundSpacingMm,
    )
}
