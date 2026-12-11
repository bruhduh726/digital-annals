package cz.inknotes.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cz.inknotes.live.LiveNetwork

/** "Show on PC over Wi-Fi": the switch, the address to open on the PC and the pairing code. */
@Composable
fun ShowOnPcDialog(onDismiss: () -> Unit) {
    val s by LiveNetwork.state.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Show on PC over Wi-Fi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Share the open page on this Wi-Fi", Modifier.weight(1f))
                    Switch(checked = s.enabled, onCheckedChange = { LiveNetwork.setEnabled(it) })
                }
                when {
                    !s.enabled -> Text(
                        "A computer on the same Wi-Fi can then show the notebook or sketch open here, live, in its web " +
                            "browser. No cable or developer options needed.",
                    )
                    s.noWifi -> Text("Connect the tablet to Wi-Fi (the same network as the PC).", color = MaterialTheme.colorScheme.error)
                    s.address == null -> Text("Starting…")
                    else -> {
                        Text("On the PC, open this address in a web browser:")
                        SelectionContainer {
                            Text(s.address!!, fontSize = 22.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        }
                        val code = s.code
                        if (code != null) {
                            Text("A computer used for the first time asks for this code:")
                            Text(code.chunked(3).joinToString(" "), fontSize = 28.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        } else {
                            Text(
                                "Pairing is locked: a wrong code was entered too often. Tap \"New code\" when you want to pair a computer.",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = { LiveNetwork.newCode() }) { Text("New code") }
                            Spacer(Modifier.width(8.dp))
                            if (s.paired > 0) OutlinedButton(onClick = { LiveNetwork.forgetComputers() }) {
                                Text(if (s.paired == 1) "Forget the paired computer" else "Forget ${s.paired} paired computers")
                            }
                        }
                    }
                }
                HorizontalDivider()
                Text(
                    "Works while Digital Annals is open on the tablet. Only computers that entered a code can watch or " +
                        "send anything. The connection is not encrypted, so use it on your own Wi-Fi or a phone's hotspot. " +
                        "University networks (e.g. eduroam) usually block it; use the USB viewer there.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
