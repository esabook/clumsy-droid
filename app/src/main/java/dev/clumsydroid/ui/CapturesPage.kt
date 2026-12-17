package dev.clumsydroid.ui

import androidx.compose.foundation.layout.Column
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import dev.clumsydroid.ClumsyVpnService
import dev.clumsydroid.impair.Capture
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Recorded .pcap files, newest first. Tap one for SHARE and DELETE. */
@Composable
fun CapturesPage(onBack: (() -> Unit)?, embedded: Boolean = false) {
    val context = LocalContext.current
    val running by ClumsyVpnService.running.collectAsState()
    val rec by Capture.state.collectAsState()
    var files by remember { mutableStateOf(Capture.list(context.filesDir)) }
    var open by remember { mutableStateOf<String?>(null) }
    var armed by remember { mutableStateOf<String?>(null) }
    val finished by Capture.finished.collectAsState()
    LaunchedEffect(rec?.file, finished) { files = Capture.list(context.filesDir) }

    PageFrame(if (onBack == null) "Traffic" else "Captures", onBack, embedded, actions = {
        val r = rec
        if (r != null) HwKey("STOP", true, { Capture.stop() }, fontSize = 10.sp, hPad = 10.dp)
        else HwKey("REC", false, { Capture.start(context.filesDir) }, led = false, fontSize = 10.sp, hPad = 10.dp)
    }) {
        PageGroup("Recordings", when {
            rec != null -> "Recording… ${formatSize(rec!!.bytes)}"
            running -> "Packets as the target apps sent and received them (raw IP; open in Wireshark). Up to 100 MB each."
            else -> "Start the VPN, then REC."
        }) {
            if (files.isEmpty()) GroupNote("No captures yet.")
            for (f in files) {
                val recording = rec?.file == f
                Column {
                    ListRow(f.name, "${formatSize(f.length())} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                        .format(Date(f.lastModified()))}" + if (recording) " · recording" else "",
                        open == f.name, { open = if (open == f.name) null else f.name })
                    if (open == f.name && !recording) {
                        Row(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconTextKey(HwIcon.SHARE, "SHARE", { share(context, f) })
                            ConfirmKey(HwIcon.TRASH, "DELETE", armed == f.name, { on -> armed = if (on) f.name else null }, {
                                f.delete(); open = null; files = Capture.list(context.filesDir)
                            }, danger = true, height = 30.dp)
                        }
                    }
                }
            }
        }
    }
}

private fun share(context: android.content.Context, f: File) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", f)
    val send = Intent(Intent.ACTION_SEND)
        .setType("application/vnd.tcpdump.pcap")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, f.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
