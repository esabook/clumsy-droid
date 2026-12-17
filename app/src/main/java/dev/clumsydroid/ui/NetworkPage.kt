package dev.clumsydroid.ui

import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.text.BasicTextField
import dev.clumsydroid.impair.label
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
    var armed by remember { mutableStateOf<String?>(null) }

    PageFrame(if (onBack == null) "Profiles" else "Network", onBack, embedded) {
        scenario?.let { s ->
            PageGroup("Running") {
                ListRow("▶ ${s.name}", "${s.index + 1}/${s.total} · ${s.step} · ${countdown(s.stepEndsAt)}", true, null) {
                    HwKey("CANCEL", false, { ScenarioRunner.cancel() }, led = false, fontSize = 10.sp, hPad = 10.dp, height = 28.dp)
                }
            }
        }

        PageGroup("Presets", "Fills in Lag, Drop and Bandwidth; the filter is kept.") {
            for (p in NetProfiles.all) {
                ListRow(p.name, p.summary, p.matches(cfg), { update(p.apply(cfg)); onBack?.invoke() })
            }
        }

        PageGroup("Saved", "Your own: every function's switches and values, without the filter.") {
            for (p in saved) {
                ListRow(p.name, "saved profile", p.matches(cfg), { update(p.applyTo(cfg)); onBack?.invoke() }) {
                    ConfirmKey(HwIcon.TRASH, "DELETE", armed == "del:${p.name}",
                        { on -> armed = if (on) "del:${p.name}" else null }, { Settings.deleteProfile(context, p.name) },
                        danger = true, height = 28.dp)
                }
            }
            GroupNote(if (saved.isEmpty()) "None yet. Change the functions until NETWORK shows Custom, then tap SAVE there."
                else "To add one: change the functions until NETWORK shows Custom, then tap SAVE there.")
        }

        PageGroup("IP version") {
            ListRow("IPv4 only", "Like a network without IPv6: IPv6 is dropped, AAAA lookups answered empty.",
                cfg.ipv4Only, { update(cfg.copy(ipv4Only = !cfg.ipv4Only)) })
        }

        val note = if (running) null else "Start the VPN to run these."
        PageGroup("Events", note ?: "One-shot; your settings come back afterwards.") {
            for (s in Scenarios.all.filter { it.event }) {
                ListRow(s.name, s.summary, scenario?.name == s.name, { ScenarioRunner.start(s.name, s.steps) }, enabled = running)
            }
        }

        PageGroup("Scenarios", note ?: "Steps through presets over time, then restores your settings.") {
            for (s in Scenarios.all.filter { !it.event }) {
                ListRow(s.name, s.summary, scenario?.name == s.name, { ScenarioRunner.start(s.name, s.steps) }, enabled = running)
            }
            for (sv in savedScenarios) {
                val sc = Scenarios.find(sv.name)
                ListRow(sv.name, sc?.summary ?: "a profile is missing: ${sv.steps}", scenario?.name == sv.name,
                    { sc?.let { ScenarioRunner.start(it.name, it.steps) } }, enabled = running && sc != null) {
                    ConfirmKey(HwIcon.TRASH, "DELETE", armed == "sc:${sv.name}",
                        { on -> armed = if (on) "sc:${sv.name}" else null }, { Settings.deleteScenario(context, sv.name) },
                        danger = true, height = 28.dp)
                }
            }
            ScenarioBuilder(saved.map { it.name })
        }

        if (onExport != null && onImport != null) {
            PageGroup("Setup", "Settings, target apps, saved profiles and scenarios as one JSON file.") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HwKey("EXPORT", false, onExport, led = false, fontSize = 10.sp, hPad = 14.dp)
                    HwKey("IMPORT", false, onImport, led = false, fontSize = 10.sp, hPad = 14.dp)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * Making a scenario without typing its syntax: a name, then steps added by tapping a network
 * (held for the chosen seconds) or "Cut connections". Collapsed to one "New scenario" row.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScenarioBuilder(savedProfiles: List<String>) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var secs by remember { mutableIntStateOf(10) }
    val steps = remember { mutableStateListOf<String>() } // "4g:10", "cut", in the order added

    if (!open) {
        Row(
            Modifier.fillMaxWidth().clickable { open = true }.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("+  New scenario", color = Hw.Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        return
    }

    fun close() { open = false; name = ""; steps.clear(); secs = 10 }
    val parsed = remember(steps.toList()) {
        if (steps.isEmpty()) null else Scenarios.parseSteps(steps.joinToString(",")) {}
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("NEW SCENARIO", style = Hw.Label.copy(fontWeight = FontWeight.Bold))

        // 1. Name
        StepLabel("1", "Name")
        Box(
            Modifier.fillMaxWidth().height(36.dp).background(Hw.Field, RoundedCornerShape(8.dp))
                .border(1.dp, Hw.PanelEdge, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (name.isEmpty()) Text("e.g. Commute", style = Hw.Value.copy(fontSize = 13.sp, color = Hw.TextDim))
            BasicTextField(name, { name = it.take(40) }, singleLine = true,
                textStyle = Hw.Value.copy(fontSize = 13.sp), cursorBrush = SolidColor(Hw.Accent),
                modifier = Modifier.fillMaxWidth())
        }

        // 2. Steps
        StepLabel("2", "Hold each step for")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in listOf(5, 10, 20, 30, 60)) Chip("${s}s", s == secs) { secs = s }
        }
        StepLabel("3", "Tap to add a step")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (p in NetProfiles.all.filter { it.key != "off" }) {
                Chip("+ " + p.name.substringBefore(" (").substringBefore(" /"), false) { steps += "${p.key}:$secs" }
            }
            for (n in savedProfiles) Chip("+ $n", false) { steps += "$n:$secs" }
            Chip("+ Cut connections", false) { steps += "cut" }
        }

        // What it will do
        Row(
            Modifier.fillMaxWidth().background(Hw.Field, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(parsed?.joinToString(" → ") { it.label() } ?: "No steps yet",
                style = if (parsed == null) Hw.Label.copy(fontSize = 12.sp) else Hw.Value,
                modifier = Modifier.weight(1f))
            if (steps.isNotEmpty()) HwKey("UNDO", false, { steps.removeAt(steps.lastIndex) },
                led = false, fontSize = 9.sp, hPad = 8.dp, height = 26.dp)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HwKey("SAVE", name.isNotBlank() && steps.isNotEmpty(), {
                val err = when {
                    name.isBlank() -> "Give it a name first"
                    steps.isEmpty() -> "Add at least one step"
                    else -> Settings.saveScenario(context, "${name.trim()} = ${steps.joinToString(", ")}")
                }
                if (err == null) {
                    TopToast.show("Scenario \"$name\" saved", ToastType.SUCCESS)
                    close()
                } else TopToast.show(err.replaceFirstChar { it.uppercase() }, ToastType.WARNING)
            }, led = false, fontSize = 10.sp, hPad = 16.dp)
            HwKey("CANCEL", false, { close() }, led = false, fontSize = 10.sp, hPad = 14.dp)
        }
    }
}

@Composable
private fun StepLabel(n: String, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(18.dp).background(Hw.Key, CircleShape), contentAlignment = Alignment.Center) {
            Text(n, style = androidx.compose.ui.text.TextStyle(color = Hw.Text, fontSize = 10.sp,
                fontWeight = FontWeight.Bold, lineHeight = 10.sp,
                lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                    androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                    androidx.compose.ui.text.style.LineHeightStyle.Trim.Both)))
        }
        Text(text, color = Hw.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

/** A small rounded choice. */
@Composable
fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Text(
        label,
        color = if (selected) Hw.Accent else Hw.Text,
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            .clip(shape)
            .background(if (selected) Hw.Accent.copy(alpha = 0.14f) else Hw.Field)
            .border(1.dp, if (selected) Hw.Accent else Hw.PanelEdge, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}
