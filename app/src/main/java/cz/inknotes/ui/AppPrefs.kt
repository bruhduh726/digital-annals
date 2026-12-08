package cz.inknotes.ui

import android.content.Context
import cz.inknotes.svg.SvgOptions

/** App-wide settings (app-private, never in the vault). */
class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)

    /** Absolute path of the vault folder, or null before setup. */
    var vaultPath: String?
        get() = prefs.getString(KEY_VAULT, null)
        set(v) = prefs.edit().putString(KEY_VAULT, v).apply()

    /** Vault-relative folder for sketches. */
    var inkFolder: String
        get() = prefs.getString(KEY_INK_FOLDER, DEFAULT_INK_FOLDER)!!
        set(v) = prefs.edit().putString(KEY_INK_FOLDER, v.trim('/')).apply()

    var svgOptions: SvgOptions
        get() = SvgOptions(
            whiteBackground = prefs.getBoolean(KEY_WHITE_BG, false),
            dots = prefs.getBoolean(KEY_EXPORT_DOTS, false),
        )
        set(v) = prefs.edit().putBoolean(KEY_WHITE_BG, v.whiteBackground).putBoolean(KEY_EXPORT_DOTS, v.dots).apply()

    var editorMonospace: Boolean
        get() = prefs.getBoolean(KEY_MONOSPACE, false)
        set(v) = prefs.edit().putBoolean(KEY_MONOSPACE, v).apply()

    /** Most recently opened notes first (vault-relative). */
    val recentNotes: List<String>
        get() = prefs.getString(KEY_RECENT, "")!!.split('\n').filter { it.isNotEmpty() }

    fun addRecentNote(path: String) {
        val list = (listOf(path) + recentNotes.filter { it != path }).take(MAX_RECENT)
        prefs.edit().putString(KEY_RECENT, list.joinToString("\n")).apply()
    }

    fun replaceRecentNote(old: String, new: String?) {
        val list = recentNotes.mapNotNull { if (it == old) new else it }.distinct()
        prefs.edit().putString(KEY_RECENT, list.joinToString("\n")).apply()
    }

    /** Rewrites the stored vault paths with [remap], once: the change and [marker] are committed together. */
    fun remapPathsOnce(marker: String, remap: (String) -> String) {
        if (prefs.getBoolean(marker, false)) return
        prefs.edit()
            .putString(KEY_RECENT, recentNotes.map(remap).joinToString("\n"))
            .putString(KEY_INK_FOLDER, remap(inkFolder))
            .putBoolean(marker, true)
            .commit()
    }

    companion object {
        private const val KEY_MONOSPACE = "editor_monospace"
        private const val KEY_RECENT = "recent_notes"
        private const val MAX_RECENT = 8
        private const val KEY_VAULT = "vault_path"
        private const val KEY_INK_FOLDER = "ink_folder"
        private const val KEY_WHITE_BG = "export_white_background"
        private const val KEY_EXPORT_DOTS = "export_dots"
        const val DEFAULT_INK_FOLDER = "attachments/ink"
    }
}
