package cz.inknotes.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import cz.inknotes.vault.Recovery
import java.io.File

/** What the Save button shows. */
enum class SaveState { SAVED, UNSAVED, SAVING, FAILED }

/** Rescue copies live in the app's private storage (not synced, kept across app updates). */
fun recoveryStore(context: Context) = Recovery(File(context.applicationContext.filesDir, "recovery"))

/** How long after the last stroke a document is saved automatically. */
const val AUTOSAVE_MS = 30_000L

/** Message for a failed save; [rescue] tells whether the rescue copy could be written. */
fun saveFailedMessage(error: Throwable, rescue: Result<Unit>): String {
    val why = error.message ?: error.javaClass.simpleName
    return if (rescue.isSuccess) "The document could not be written ($why).\n\n" +
        "Your writing stays on this page, and a rescue copy of it was stored, so nothing is lost even if you leave."
    else "The document could not be written ($why), and the rescue copy failed too (${rescue.exceptionOrNull()?.message}).\n\n" +
        "Do not leave this page; try again."
}

/** A failed save must not go unnoticed (a toast would be cut off), so it is a dialog. */
@Composable
fun SaveFailedDialog(message: String, onRetry: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Saving failed") },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onRetry) { Text("Try again") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}

/** Offers back the strokes of a rescue copy. Dismissing keeps the copy for next time. */
@Composable
fun RecoveryDialog(copy: Recovery.Copy, onRestore: () -> Unit, onDiscard: () -> Unit, onLater: () -> Unit) {
    val context = LocalContext.current
    val time = DateUtils.formatDateTime(
        context, copy.savedAt,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
    )
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text("Rescued writing") },
        text = {
            Text(
                "Saving failed on $time. A rescue copy of the page (${copy.strokes.size} strokes) was kept. " +
                    "Restore adds the strokes that are missing here; nothing is removed.",
            )
        },
        confirmButton = { TextButton(onClick = onRestore) { Text("Restore") } },
        dismissButton = {
            TextButton(onClick = onDiscard) { Text("Discard copy", color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = onLater) { Text("Later") }
        },
    )
}
