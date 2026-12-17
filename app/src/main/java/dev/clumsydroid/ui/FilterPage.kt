package dev.clumsydroid.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.clumsydroid.impair.FilterPresets
import dev.clumsydroid.impair.Hosts

/** Ready-made filters, then the hosts the target app has just talked to (DNS and TLS SNI). */
@Composable
fun FilterPage(current: String, onPick: (String) -> Unit, onBack: () -> Unit, embedded: Boolean = false) {
    val hosts = remember { Hosts.recent() }
    PageFrame("Filter presets", onBack, embedded) {
        PageGroup("Presets") {
            for (p in FilterPresets.all) {
                ListRow(p.name, p.filter.ifEmpty { "(no filter)" }, p.filter == current, { onPick(p.filter) })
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
