package dev.clumsydroid.ui

import androidx.compose.foundation.layout.Column
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import dev.clumsydroid.Settings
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
import dev.clumsydroid.ReportActivity
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.impair.ReportFiles
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Recorded .pcap files and saved HTML reports, newest first. Tap one for its keys. */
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
    val savedReports by ReportFiles.saved.collectAsState()
    var reports by remember { mutableStateOf(ReportFiles.list(context.filesDir)) }
    LaunchedEffect(savedReports, running) { reports = ReportFiles.list(context.filesDir) }
    val autoRecord by Settings.autoRecord.collectAsState()
    val saveReports by Settings.saveReports.collectAsState()

    PageFrame(if (onBack == null) "Traffic" else "Captures", onBack, embedded, actions = {
        val r = rec
        if (r != null) HwKey("STOP", true, { Capture.stop() }, fontSize = 10.sp, hPad = 10.dp)
        else HwKey("REC", false, { Capture.start(context.filesDir) }, led = false, fontSize = 10.sp, hPad = 10.dp)
    }) {
        PageGroup("Recordings", when {
            rec != null && !running -> "Armed: recording starts with the VPN."
            rec != null -> "Recording… ${formatSize(rec!!.bytes)}"
            else -> "Packets as the target apps sent and received them (raw IP; open in Wireshark). Up to 100 MB each. " +
                "REC works any time: with the VPN off, recording starts with it."
        }) {
            val toggleRecord = { Settings.setAutoRecord(context, !autoRecord) }
            ListRow("Record every session", if (autoRecord) "On · REC starts by itself with the VPN" else "Off · only when you tap REC",
                false, toggleRecord) { HwSwitch(autoRecord, false, "Record every session", toggleRecord) }
            if (files.isEmpty()) GroupNote("No captures yet.")
            for (f in files) {
                val recording = rec?.file == f
                Column {
                    ListRow(f.name, "${formatSize(f.length())} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                        .format(Date(f.lastModified()))}" + if (recording) " · recording" else "",
                        open == f.name, { open = if (open == f.name) null else f.name })
                    if (open == f.name && !recording) {
                        Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconTextKey(HwIcon.SHARE, "SHARE", { share(context, f, "application/vnd.tcpdump.pcap") })
                            ConfirmKey(HwIcon.TRASH, "DELETE", armed == f.name, { on -> armed = if (on) f.name else null }, {
                                f.delete(); open = null; files = Capture.list(context.filesDir)
                            }, danger = true, height = 30.dp)
                        }
                    }
                }
            }
            // Remembered: the page recomposes on every recording tick, and length() reads the disk.
            val recFile = rec?.file
            val done = remember(files, recFile) { files.filter { it != recFile } }
            val doneSize = remember(done) { done.sumOf { it.length() } }
            if (done.isNotEmpty()) DeleteAllRow("${done.size} file${if (done.size > 1) "s" else ""} · ${formatSize(doneSize)}",
                armed == "all:captures", { on -> armed = if (on) "all:captures" else null }) {
                done.forEach { it.delete() }; open = null; files = Capture.list(context.filesDir)
            }
        }
        PageGroup("Reports", if (running) "This session is being measured; its report is saved when the VPN stops."
            else "One per session: delay, throughput and loss over time, per phase. Saved when the VPN stops; the last ${ReportFiles.KEEP} are kept.") {
            val toggleReports = { Settings.setSaveReports(context, !saveReports) }
            ListRow("Save a report for each session", if (saveReports) "On" else "Off · sessions are not saved",
                false, toggleReports) { HwSwitch(saveReports, false, "Save reports", toggleReports) }
            if (reports.isEmpty()) GroupNote("No reports yet.")
            for (f in reports) {
                val key = "report:" + f.name
                Column {
                    ListRow(reportTitle(f), "${formatSize(f.length())} · saved ${DateFormat.getTimeInstance(DateFormat.SHORT)
                        .format(Date(f.lastModified()))}", open == key, { open = if (open == key) null else key })
                    if (open == key) {
                        Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            IconTextKey(HwIcon.VIEW, "OPEN", {
                                context.startActivity(Intent(context, ReportActivity::class.java)
                                    .putExtra(ReportActivity.EXTRA_NAME, f.name))
                            })
                            IconTextKey(HwIcon.SHARE, "SHARE", { share(context, f, "text/html") })
                            ConfirmKey(HwIcon.TRASH, "DELETE", armed == key, { on -> armed = if (on) key else null }, {
                                f.delete(); open = null; reports = ReportFiles.list(context.filesDir)
                            }, danger = true, height = 30.dp)
                        }
                    }
                }
            }
            if (reports.isNotEmpty()) DeleteAllRow("${reports.size} report${if (reports.size > 1) "s" else ""}",
                armed == "all:reports", { on -> armed = if (on) "all:reports" else null }) {
                reports.forEach { it.delete() }; open = null; reports = ReportFiles.list(context.filesDir)
            }
        }
    }
}

/** The last row of a list: how much is in it, and DELETE ALL (tap twice). */
@Composable
private fun DeleteAllRow(summary: String, armed: Boolean, onArm: (Boolean) -> Unit, onDelete: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(summary, style = Hw.Label, modifier = Modifier.weight(1f))
        ConfirmKey(HwIcon.TRASH, "DELETE ALL", armed, onArm, onDelete, danger = true, height = 30.dp)
    }
}

/** "Report 18 Dec 2026, 09:38" from clumsy-report-20261218-093803.html; the file name if it does not parse. */
private fun reportTitle(f: File): String {
    val stamp = f.name.removePrefix("clumsy-report-").removeSuffix(".html")
    return try {
        val d = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).parse(stamp) ?: return f.name
        "Report " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(d)
    } catch (_: java.text.ParseException) {
        f.name
    }
}

private fun share(context: android.content.Context, f: File, type: String) {
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", f)
    val send = Intent(Intent.ACTION_SEND)
        .setType(type)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, f.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
