package dev.clumsydroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.clumsydroid.ClumsyVpnService
import dev.clumsydroid.Settings
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.NetProfiles
import dev.clumsydroid.impair.SavedProfiles
import dev.clumsydroid.impair.SavedScenarios
import dev.clumsydroid.impair.ScenarioRunner
import dev.clumsydroid.impair.Scenarios

/**
 * Network presets, the user's saved profiles, one-shot events and scenarios, and (in the
 * activity) export / import of the whole setup.
 */
@Composable
fun NetworkPage(
    cfg: ClumsyConfig,
    update: (ClumsyConfig) -> Unit,
    onBack: (() -> Unit)?,
    embedded: Boolean = false,
    onExport: (() -> Unit)? = null,
    onImport: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val running by ClumsyVpnService.running.collectAsState()
    val scenario by ScenarioRunner.state.collectAsState()
    val saved by SavedProfiles.list.collectAsState()
    val savedScenarios by SavedScenarios.list.collectAsState()
    var scenarioError by remember { mutableStateOf<String?>(null) }
    var armed by remember { mutableStateOf<String?>(null) }
    var nameError by remember { mutableStateOf<String?>(null) }

    PageFrame(if (onBack == null) "Profiles" else "Network", onBack, embedded) {
        scenario?.let { s ->
            PageSection("Running")
            ListRow("▶ ${s.name}", "${s.index + 1}/${s.total} · ${s.step} · ${countdown(s.stepEndsAt)}", true, null) {
                HwKey("CANCEL", false, { ScenarioRunner.cancel() }, led = false, fontSize = 10.sp, hPad = 10.dp, height = 28.dp)
            }
        }

        PageSection("Presets", "Fills in Lag, Drop and Bandwidth; the filter is kept.")
        for (p in NetProfiles.all) {
            ListRow(p.name, p.summary, p.matches(cfg), { update(p.apply(cfg)); onBack?.invoke() })
        }

        PageSection("Saved", "Your own: every function's switches and values, without the filter.")
        for (p in saved) {
            ListRow(p.name, "saved profile", p.matches(cfg), { update(p.applyTo(cfg)); onBack?.invoke() }) {
                ConfirmKey(HwIcon.CLOSE, "DELETE", armed == "del:${p.name}",
                    { on -> armed = if (on) "del:${p.name}" else null }, { Settings.deleteProfile(context, p.name) },
                    danger = true, height = 28.dp)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ValueField(null, "", "", { t ->
                val n = t.trim()
                nameError = when {
                    n.isEmpty() -> null
                    n.length > 40 -> "40 characters at most"
                    NetProfiles.byKey(n) != null || n.contains(',') || n.contains(':') -> "pick another name"
                    else -> null
                }
                if (n.isNotEmpty() && nameError == null) Settings.saveProfile(context, n, cfg)
                nameError == null
            }, Modifier.weight(1f), text = true, placeholder = "save current settings as…")
        }
        nameError?.let { androidx.compose.material3.Text(it, color = Hw.Danger, fontSize = 10.sp,
            modifier = Modifier.padding(horizontal = 14.dp)) }

        PageSection("IP version")
        ListRow("IPv4 only", "like a network without IPv6: IPv6 is dropped, AAAA lookups answered empty",
            cfg.ipv4Only, { update(cfg.copy(ipv4Only = !cfg.ipv4Only)) })

        val note = if (running) null else "Start the VPN to run these."
        PageSection("Events", note ?: "One-shot; your settings come back afterwards.")
        for (s in Scenarios.all.filter { it.event }) {
            ListRow(s.name, s.summary, scenario?.name == s.name, { ScenarioRunner.start(s.name, s.steps) }, enabled = running)
        }
        PageSection("Scenarios", note ?: "Steps through presets over time, then restores your settings.")
        for (s in Scenarios.all.filter { !it.event }) {
            ListRow(s.name, s.summary, scenario?.name == s.name, { ScenarioRunner.start(s.name, s.steps) }, enabled = running)
        }
        for (sv in savedScenarios) {
            val sc = Scenarios.find(sv.name)
            ListRow(sv.name, sc?.summary ?: "a profile is missing: ${sv.steps}", scenario?.name == sv.name,
                { sc?.let { ScenarioRunner.start(it.name, it.steps) } }, enabled = running && sc != null) {
                ConfirmKey(HwIcon.CLOSE, "DELETE", armed == "sc:${sv.name}",
                    { on -> armed = if (on) "sc:${sv.name}" else null }, { Settings.deleteScenario(context, sv.name) },
                    danger = true, height = 28.dp)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ValueField(null, "", "", { t ->
                scenarioError = if (t.isBlank()) null else Settings.saveScenario(context, t)
                scenarioError == null
            }, Modifier.weight(1f), text = true, placeholder = "new: name = 4g:10, offline:5")
        }
        scenarioError?.let { androidx.compose.material3.Text(it, color = Hw.Danger, fontSize = 10.sp,
            modifier = Modifier.padding(horizontal = 14.dp)) }

        if (onExport != null && onImport != null) {
            PageSection("Setup", "Settings, target app, saved profiles and scenarios as one JSON file.")
            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HwKey("EXPORT", false, onExport, led = false, fontSize = 10.sp, hPad = 14.dp)
                HwKey("IMPORT", false, onImport, led = false, fontSize = 10.sp, hPad = 14.dp)
            }
        }
    }
}
