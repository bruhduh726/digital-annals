package cz.inknotes.vault

/**
 * Checks that the app can list, create, read, rename and delete files in the vault, e.g. inside
 * the Nextcloud app's `Android/media` folder, and leaves nothing behind.
 */
object VaultSelfTest {

    data class Step(val name: String, val ok: Boolean, val error: String? = null)

    private const val PROBE = ".inknotes-selftest.txt"
    private const val RENAMED = ".inknotes-selftest-renamed.txt"

    fun run(fs: VaultFs): List<Step> {
        val steps = ArrayList<Step>()
        fun step(name: String, action: () -> Unit): Boolean {
            val result = runCatching(action)
            steps += Step(name, result.isSuccess, result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName })
            return result.isSuccess
        }
        val payload = "InkNotes vault self-test".toByteArray()
        step("List folder") { fs.list("") }
        if (step("Create file") { fs.writeAtomic(PROBE, payload) }) {
            step("Read file") { check(fs.readBytes(PROBE).contentEquals(payload)) { "content differs" } }
            if (step("Rename file") { fs.rename(PROBE, RENAMED) }) {
                step("Delete file") { fs.delete(RENAMED); check(!fs.exists(RENAMED)) { "still there" } }
            } else {
                runCatching { fs.delete(PROBE) }
            }
        }
        return steps
    }
}
