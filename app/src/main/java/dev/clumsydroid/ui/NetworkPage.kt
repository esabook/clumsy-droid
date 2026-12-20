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
import dev.clumsydroid.impair.Scenario
import dev.clumsydroid.impair.Step
import dev.clumsydroid.impair.Impairer
import dev.clumsydroid.impair.durationText
import androidx.compose.runtime.LaunchedEffect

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
    val last by ScenarioRunner.last.collectAsState()
    val fixedSeed by Impairer.fixedSeed.collectAsState()
    var armed by remember { mutableStateOf<String?>(null) }
    // What the builder edits: a saved scenario, a copy of a built-in one, or null for a new one.
    var draft by remember { mutableStateOf<Draft?>(null) }

    PageFrame(if (onBack == null) "Profiles" else "Network", onBack, embedded) {
        val s = scenario
        if (s != null) {
            PageGroup("Running") {
                val loop = if (s.loops > 1) "Loop ${s.loop + 1}/${s.loops} · " else ""
                ListRow((if (s.paused) "⏸ " else "▶ ") + s.name,
                    "${loop}step ${s.index + 1}/${s.total} · ${s.step} · ${scenarioLeft(s)}\n" +
                        (s.next?.let { "Next: $it · " } ?: "Last step · ") + "${clockLeft(s, total = true)} in all · seed ${s.seed}",
                    true, null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HwKey("NEXT", false, { ScenarioRunner.next() }, led = false, fontSize = 10.sp, hPad = 10.dp, height = 28.dp)
                        HwKey("CANCEL", false, { ScenarioRunner.cancel() }, led = false, fontSize = 10.sp, hPad = 10.dp, height = 28.dp)
                    }
                }
            }
        } else last?.let { l ->
            PageGroup("Last run", if (running) "Runs it again with the same steps, loops and seed." else "Start the VPN to run it again.") {
                ListRow("↻ ${l.name}", (if (l.loops > 1) "×${l.loops} · " else "") + "seed ${l.seed}", false, null) {
                    if (running) HwKey("RUN AGAIN", false, { ScenarioRunner.again() }, led = false, fontSize = 10.sp, hPad = 10.dp, height = 28.dp)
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
            GroupNote(if (saved.isEmpty()) "None yet. Change the functions until PRESET shows Custom, then tap SAVE there."
                else "To add one: change the functions until PRESET shows Custom, then tap SAVE there.")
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

        PageGroup("Scenarios", note ?: "Steps through networks over time, then restores your settings. COPY makes one your own.") {
            for (sc in Scenarios.all.filter { !it.event }) {
                ListRow(sc.name, scenarioSummary(sc), scenario?.name == sc.name,
                    { ScenarioRunner.start(sc.name, sc.steps, sc.loops) }, enabled = running) {
                    HwKey("COPY", false, { draft = Draft("", "", sc.steps, sc.loops) }, led = false, fontSize = 9.sp, hPad = 8.dp, height = 28.dp)
                }
            }
            for (sv in savedScenarios) {
                val sc = Scenarios.find(sv.name)
                ListRow(sv.name, sc?.let(::scenarioSummary) ?: "a profile is missing: ${sv.steps}", scenario?.name == sv.name,
                    { sc?.let { ScenarioRunner.start(it.name, it.steps, it.loops) } }, enabled = running && sc != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (sc != null) HwKey("EDIT", false, { draft = Draft(sv.name, sv.name, sc.steps, sc.loops) },
                            led = false, fontSize = 9.sp, hPad = 8.dp, height = 28.dp)
                        ConfirmKey(HwIcon.TRASH, "DELETE", armed == "sc:${sv.name}",
                            { on -> armed = if (on) "sc:${sv.name}" else null }, { Settings.deleteScenario(context, sv.name) },
                            danger = true, height = 28.dp)
                    }
                }
            }
            ScenarioBuilder(saved.map { it.name }, draft, onDraft = { draft = it })
        }

        PageGroup("Random seed", "Drop, jitter and the other random choices follow a seed. The same seed repeats " +
            "the same decisions for the same traffic; each run's seed is in its report. Example: with Drop 10% and " +
            "seed 42, a test that sends the same requests loses the same packets, say the 3rd, 12th and 19th, every run; " +
            "with seed 43 it loses other ones, still about 10%. So a bug seen with one seed can be repeated.") {
            val toggleSeed = {
                Settings.setSeed(context, if (fixedSeed > 0) 0 else Impairer.seed.takeIf { it > 0 } ?: Impairer.newSeed())
            }
            ListRow("Fixed seed", if (fixedSeed > 0) "Every run uses the seed below" else "Off: each run takes a new seed",
                fixedSeed > 0, toggleSeed) {
                HwSwitch(fixedSeed > 0, false, "Fixed seed", toggleSeed)
            }
            // A seed has no unit: it is only where the random sequence starts.
            if (fixedSeed > 0) Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 12.dp)) {
                ValueField("Seed", fixedSeed.toString(), "", { t ->
                    val v = t.trim().toLongOrNull()
                    if (v == null || v <= 0) { TopToast.show("A positive whole number", ToastType.WARNING); false }
                    else { Settings.setSeed(context, v); true }
                }, Modifier.fillMaxWidth(), height = 40.dp)
                Spacer(Modifier.height(4.dp))
                Text("Any whole number, no unit: not a time or a count, only where the random choices start. " +
                    "Same seed + same traffic = same drops and delays.", style = Hw.Label)
            }
        }

        if (onExport != null && onImport != null) {
            PageGroup("Setup", "Settings, target apps, saved profiles and scenarios as one JSON file.") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HwKey("EXPORT", false, onExport, led = false, fontSize = 10.sp, hPad = 14.dp)
                    HwKey("IMPORT", false, onImport, led = false, fontSize = 10.sp, hPad = 14.dp)
                }
            }
            if (dev.clumsydroid.usage.Usage.available) {
                val usage by dev.clumsydroid.usage.Usage.consent.collectAsState()
                PageGroup(IMPROVEMENT_PROGRAM, USAGE_SUMMARY) {
                    val toggleUsage = { Settings.setUsage(context, usage != true) }
                    ListRow(IMPROVEMENT_PROGRAM,
                        IMPROVEMENT_TEXT + if (usage == true) " · on; turning it off deletes what is not sent yet" else " · off",
                        usage == true, toggleUsage) {
                        HwSwitch(usage == true, false, IMPROVEMENT_PROGRAM, toggleUsage)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** What the scenario builder starts from: [original] is the saved name being edited ("" for a new one). */
class Draft(val original: String, val name: String, val steps: List<Step>, val loops: Int)

/** "4G 20s → Offline 15s → 4G 20s · ×3 · 2 min 45 s in all". */
fun scenarioSummary(sc: Scenario): String =
    sc.summary + (if (sc.loops > 1) " · ×${sc.loops}" else "") + " · " + durationText(sc.totalMs) + (if (sc.loops > 1) " in all" else "")

/** Left of the current step: "12s left", "1:05 left", or frozen while paused. */
@Composable
fun scenarioLeft(s: ScenarioRunner.State): String = if (s.paused) "paused, ${clock(s.stepLeft())} left" else clockLeft(s, total = false) + " left"

/** Left of the step or of the whole run, refreshed while shown. */
@Composable
fun clockLeft(s: ScenarioRunner.State, total: Boolean): String {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(s) { while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(250) } }
    return clock(if (total) s.totalLeft(now) else s.stepLeft(now))
}

/** "12s", "1:05", "1:02:03". */
fun clock(ms: Long): String {
    val t = (ms + 999) / 1000
    return when {
        t >= 3600 -> "%d:%02d:%02d".format(java.util.Locale.ROOT, t / 3600, t % 3600 / 60, t % 60)
        t >= 60 -> "%d:%02d".format(java.util.Locale.ROOT, t / 60, t % 60)
        else -> "${t}s"
    }
}

/**
 * Making or editing a scenario without typing its syntax: a name, steps added by tapping a network,
 * custom values or "Cut connections", reordered or removed in the list, and how many times it
 * repeats. Collapsed to one "New scenario" row; [draft] opens it on an existing one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScenarioBuilder(savedProfiles: List<String>, draft: Draft?, onDraft: (Draft?) -> Unit) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var secs by remember { mutableIntStateOf(10) }
    var loops by remember { mutableIntStateOf(1) }
    val steps = remember { mutableStateListOf<Step>() }
    var custom by remember { mutableStateOf(false) }
    var rtt by remember { mutableStateOf("200") }
    var jitter by remember { mutableStateOf("40") }
    var loss by remember { mutableStateOf("1") }
    var down by remember { mutableStateOf("1000") }
    var up by remember { mutableStateOf("500") }

    LaunchedEffect(draft) {
        val d = draft ?: return@LaunchedEffect
        original = d.original; name = d.name; loops = d.loops
        steps.clear(); steps.addAll(d.steps)
        custom = false
        open = true
    }

    if (!open) {
        Row(
            Modifier.fillMaxWidth().clickable { original = ""; open = true }.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("+  New scenario", color = Hw.Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        return
    }

    fun close() { open = false; original = ""; name = ""; steps.clear(); secs = 10; loops = 1; custom = false; onDraft(null) }
    val ms = secs * 1000L

    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (original.isEmpty()) "NEW SCENARIO" else "EDIT SCENARIO", style = Hw.Label.copy(fontWeight = FontWeight.Bold))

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
        if (original.isNotEmpty() && !name.trim().equals(original, ignoreCase = true)) {
            Text("Saving under another name keeps \"$original\" and makes a copy.", style = Hw.Label.copy(fontSize = 11.sp))
        }

        // 2. Step length
        StepLabel("2", "Each new step lasts")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (v in listOf(5, 10, 20, 30, 60, 120)) Chip(if (v < 60) "${v}s" else "${v / 60} min", v == secs) { secs = v }
        }

        // 3. Add steps
        StepLabel("3", "Tap to add a step")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (p in NetProfiles.all.filter { it.key != "off" }) {
                Chip("+ " + p.name.substringBefore(" (").substringBefore(" /"), false) { steps += Step.Network(p.key, ms) }
            }
            for (n in savedProfiles) Chip("+ $n", false) { steps += Step.Network(n, ms) }
            Chip("+ Custom values", custom) { custom = !custom }
            Chip("+ Cut connections", false) { steps += Step.Cut }
        }
        if (custom) {
            Column(Modifier.fillMaxWidth().background(Hw.Field, RoundedCornerShape(8.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Round trip and jitter split over both directions, like the presets.", style = Hw.Label.copy(fontSize = 11.sp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ValueField("RTT", rtt, "ms", { rtt = it.trim(); true }, Modifier.weight(1f))
                    ValueField("Jitter", jitter, "ms", { jitter = it.trim(); true }, Modifier.weight(1f))
                    ValueField("Loss", loss, "%", { loss = it.trim(); true }, Modifier.weight(1f), decimal = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    ValueField("Down", down, "kbps", { down = it.trim(); true }, Modifier.weight(1f))
                    ValueField("Up", up, "kbps", { up = it.trim(); true }, Modifier.weight(1f))
                    HwKey("ADD", false, {
                        var err: String? = null
                        val v = Scenarios.parseValues("rtt=${rtt.ifEmpty { "0" }}/jitter=${jitter.ifEmpty { "0" }}/" +
                            "loss=${loss.ifEmpty { "0" }}/down=${down.ifEmpty { "0" }}/up=${up.ifEmpty { "0" }}") { err = it }
                        if (v == null) TopToast.show(err!!.replaceFirstChar { it.uppercase() }, ToastType.WARNING)
                        else steps += Step.Values(v, ms)
                    }, led = false, fontSize = 10.sp, hPad = 12.dp)
                }
            }
        }

        // 4. The steps, in order
        StepLabel("4", "Steps")
        Column(Modifier.fillMaxWidth().background(Hw.Field, RoundedCornerShape(8.dp)).padding(vertical = 4.dp)) {
            if (steps.isEmpty()) Text("No steps yet", style = Hw.Label.copy(fontSize = 12.sp),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp))
            steps.forEachIndexed { i, st ->
                Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${i + 1}. ${st.label()}", style = Hw.Value.copy(fontSize = 12.sp), modifier = Modifier.weight(1f))
                    if (i > 0) HwKey("▲", false, { steps.add(i - 1, steps.removeAt(i)) }, led = false, fontSize = 9.sp, hPad = 7.dp, height = 26.dp)
                    if (i < steps.lastIndex) HwKey("▼", false, { steps.add(i + 1, steps.removeAt(i)) }, led = false, fontSize = 9.sp, hPad = 7.dp, height = 26.dp)
                    HwKey("✕", false, { steps.removeAt(i) }, led = false, fontSize = 9.sp, hPad = 7.dp, height = 26.dp)
                }
            }
        }

        // 5. Repeat
        StepLabel("5", "Repeat")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HwKey("−", false, { if (loops > 1) loops-- }, led = false, fontSize = 12.sp, hPad = 12.dp, height = 28.dp)
            Text("×$loops", style = Hw.Value.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold))
            HwKey("+", false, { if (loops < Scenario.MAX_LOOPS) loops++ }, led = false, fontSize = 12.sp, hPad = 12.dp, height = 28.dp)
            val loopMs = steps.sumOf { it.ms }
            Text(if (steps.isEmpty()) "" else durationText(loopMs * loops) + (if (loops > 1) " in all" else ""),
                style = Hw.Label.copy(fontSize = 12.sp), modifier = Modifier.weight(1f))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HwKey("SAVE", name.isNotBlank() && steps.isNotEmpty(), {
                val err = when {
                    name.isBlank() -> "Give it a name first"
                    steps.isEmpty() -> "Add at least one step"
                    else -> Settings.saveScenario(context, name.trim(), steps.toList(), loops)
                }
                if (err == null) {
                    TopToast.show("Scenario \"${name.trim()}\" saved", ToastType.SUCCESS)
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
