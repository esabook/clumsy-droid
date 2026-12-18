package dev.clumsydroid.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.clumsydroid.impair.FilterPresets
import dev.clumsydroid.impair.Hosts
import java.util.Locale

/** The filter guide the README links to; in Indonesian when the phone is. */
private fun filterGuideUrl(): String {
    val id = Locale.getDefault().language.let { it == "in" || it == "id" }
    return "https://github.com/esabook/clumsy-droid/blob/main/docs/" + if (id) "filter.id.md" else "filter.md"
}

/** Ready-made filters, then the hosts the target app has just talked to (DNS and TLS SNI). */
@Composable
fun FilterPage(current: String, onPick: (String) -> Unit, onBack: () -> Unit, embedded: Boolean = false) {
    val hosts = remember { Hosts.recent() }
    val context = LocalContext.current
    PageFrame("Filter presets", onBack, embedded) {
        PageGroup("Presets", "A filter picks which traffic of the target apps gets disturbed; the rest passes " +
            "untouched. It always matches the server end, so it works the same for inbound and outbound.") {
            // PageGroup draws the lines between rows.
            for (p in FilterPresets.all) {
                PresetRow(p.name, p.use, p.filter.ifEmpty { "(no filter)" }, p.filter == current) { onPick(p.filter) }
            }
        }
        PageGroup("Write your own", "Type in the FILTER field on Home. Words side by side mean and; " +
            "not and or work too, with ( ) for grouping.") {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Example("udp port 7777", "UDP to port 7777")
                Example("host api.example.com", "that host and its subdomains")
                Example("tcp 443 and not host cdn.example.com", "HTTPS, except the CDN")
                Example("ip 10.0.0.0/8", "one address range")
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = "Open the filter guide") {
                        runCatching {
                            // The floating panel has no activity of its own.
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(filterGuideUrl()))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                HwGlyph(HwIcon.CIRCLE_HELP, Hw.Accent, 20.dp)
                Column(Modifier.weight(1f)) {
                    Text("Filter guide", color = Hw.Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text("Full syntax, more examples and common uses (opens GitHub)", style = Hw.Label)
                }
                HwGlyph(HwIcon.EXTERNAL_LINK, Hw.Accent, 18.dp)
            }
        }
        PageGroup("Seen hosts", if (hosts.isEmpty()) null else "Hosts the target app just contacted, newest first.") {
            for (h in hosts) {
                val f = "host $h"
                ListRow(h, f, f == current, { onPick(f) })
            }
            if (hosts.isEmpty()) GroupNote("None yet: use the target app while the VPN is on.")
        }
    }
}

/** One line: the name and ⓘ (what it is for, and the filter); the iOS check marks the one in use. */
@Composable
private fun PresetRow(name: String, use: String, filter: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(if (selected) Hw.LedOn.copy(alpha = 0.08f) else Color.Transparent)
            .padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, color = if (selected) Hw.Accent else Hw.Text, fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier.weight(1f, fill = false))
                InfoTip("About $name", listOf(name to use, "Filter" to filter), setOf(name))
            }
        }
        if (selected) HwGlyph(HwIcon.CHECK, Hw.Accent, 18.dp)
    }
}

@Composable
private fun Example(filter: String, meaning: String) {
    Column {
        Text(filter, style = Hw.Number.copy(fontSize = 12.sp, color = Hw.Accent))
        Text(meaning, style = Hw.Label)
    }
}
