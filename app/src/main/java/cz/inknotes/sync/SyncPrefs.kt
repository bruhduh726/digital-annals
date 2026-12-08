package cz.inknotes.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Sync settings and the encrypted app password (app-private, never in the vault). */
class SyncPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE)

    var server: String?
        get() = prefs.getString("server", null)
        private set(v) = prefs.edit().putString("server", v).apply()
    var loginName: String?
        get() = prefs.getString("login_name", null)
        private set(v) = prefs.edit().putString("login_name", v).apply()
    var userId: String?
        get() = prefs.getString("user_id", null)
        private set(v) = prefs.edit().putString("user_id", v).apply()

    val appPassword: String?
        get() = prefs.getString("app_password", null)?.let { runCatching { KeystoreCipher.decrypt(it) }.getOrNull() }

    val account: NextcloudAccount?
        get() {
            val s = server ?: return null
            val l = loginName ?: return null
            val u = userId ?: return null
            val p = appPassword ?: return null
            return NextcloudAccount(s, l, p, u)
        }

    fun saveAccount(account: NextcloudAccount) {
        prefs.edit()
            .putString("server", account.server)
            .putString("login_name", account.loginName)
            .putString("user_id", account.userId)
            .putString("app_password", KeystoreCipher.encrypt(account.appPassword))
            .apply()
    }

    fun disconnect() {
        prefs.edit().remove("login_name").remove("user_id").remove("app_password").apply()
    }

    /**
     * Before the vault mirrored the whole Nextcloud: the server folder that mirrored the vault root
     * (null if never chosen). Only read by [cz.inknotes.ui.RootLayoutMigration].
     */
    val legacyRemoteFolder: String?
        get() = prefs.getString("remote_folder", null)?.trim('/')

    /** Before the vault mirrored the whole Nextcloud: vault-relative folders that synced ("" = all). */
    val legacySyncedFolders: Set<String>
        get() = prefs.getStringSet("synced_folders", null) ?: setOf("")

    /**
     * Folders (relative to the Nextcloud root) kept completely on this device: files added on the
     * server are downloaded by every sync. Everything else is downloaded only when opened.
     */
    var offlineFolders: Set<String>
        get() = prefs.getStringSet("offline_folders", null) ?: emptySet()
        set(v) {
            prefs.edit().putStringSet("offline_folders", v).commit()
        }

    var autoAfterSave: Boolean
        get() = prefs.getBoolean("auto_after_save", true)
        set(v) = prefs.edit().putBoolean("auto_after_save", v).apply()

    var autoOnResume: Boolean
        get() = prefs.getBoolean("auto_on_resume", true)
        set(v) = prefs.edit().putBoolean("auto_on_resume", v).apply()

    val isReady: Boolean get() = account != null
}

/** AES-GCM with a key that never leaves the Android Keystore. */
object KeystoreCipher {
    private const val ALIAS = "inknotes-sync"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return b64(cipher.iv) + ":" + b64(data)
    }

    fun decrypt(stored: String): String {
        val (iv, data) = stored.split(':').map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return String(cipher.doFinal(data), Charsets.UTF_8)
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
}
