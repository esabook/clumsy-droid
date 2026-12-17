package dev.clumsydroid.ui

import dev.clumsydroid.Settings
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Filter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.impair.NetProfiles
import dev.clumsydroid.impair.SavedProfiles
import dev.clumsydroid.impair.ScenarioRunner
import androidx.compose.runtime.collectAsState
import dev.clumsydroid.impair.Fn
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import dev.clumsydroid.impair.Impairer
import kotlinx.coroutines.delay

/** Palette from the system light/dark setting, plus a matching Material theme. */
@Composable
fun ClumsyTheme(content: @Composable () -> Unit) {
    val p = if (isSystemInDarkTheme()) DarkHw else LightHw
    CompositionLocalProvider(LocalHw provides p) {
        MaterialTheme(
            colorScheme = (if (p.isDark) darkColorScheme() else lightColorScheme()).copy(
                background = p.background, surface = p.panel, surfaceContainer = p.panel,
                onSurface = p.text, primary = p.accent,
            ),
            content = content,
        )
    }
}

/** Per-function hit counts and (in, out) packet counts, polled twice a second while running. */
@Composable
fun rememberCounters(running: Boolean): Pair<SnapshotStateList<Long>, Pair<Long, Long>> {
    val hits = remember { mutableStateListOf(*Array(Fn.entries.size) { 0L }) }
    var packets by remember { mutableStateOf(0L to 0L) }
    LaunchedEffect(running) {
        while (running) {
            for (i in hits.indices) hits[i] = Impairer.hits.get(i)
            packets = Impairer.packets.get(Direction.INBOUND.ordinal) to Impairer.packets.get(Direction.OUTBOUND.ordinal)
            delay(500)
        }
    }
    return hits to packets
}

/**
 * The filter expression (see Filter): blank is all of the target's traffic. A bad expression
 * is not applied; the reason shows underneath until the next edit. The key on the right opens
 * the presets page (FilterPage).
 */
@Composable
fun FilterField(cfg: ClumsyConfig, update: (ClumsyConfig) -> Unit, onPresets: () -> Unit, label: String? = "Filter") {
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(cfg.filter) { error = null }
    Column {
        if (label != null) {
            Text(label.uppercase(), style = Hw.Label)
            Spacer(Modifier.height(3.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ValueField(null, cfg.filter, "", { t ->
                error = Filter.check(t)
                if (error == null) update(cfg.copy(filter = Filter.normalize(t)))
                error == null
            }, Modifier.weight(1f), text = true, placeholder = "all traffic")
            IconKey(HwIcon.LIST, "Filter presets", false, onPresets)
        }
        error?.let {
            Spacer(Modifier.height(3.dp))
            Text(it, color = Hw.Danger, fontSize = 10.sp)
        }
    }
}

/** The network row, then all eight functions in clumsy's order, separated by dividers. */
@Composable
fun FunctionRack(cfg: ClumsyConfig, hits: List<Long>, update: (ClumsyConfig) -> Unit, onNetwork: () -> Unit, gap: Int = 10) {
    Column {
        NetworkRow(cfg, onNetwork)
        for (fn in Fn.entries) {
            HorizontalDivider(color = Hw.Divider, thickness = 1.dp, modifier = Modifier.padding(vertical = gap.dp))
            FunctionRow(fn, cfg, hits[fn.ordinal], update, Modifier)
        }
    }
}

/**
 * What the network currently is: a running scenario (with its countdown), a preset or saved
 * profile, or "Custom". Tapping it opens NetworkPage. While Custom, SAVE keeps the settings as a
 * profile: the name is typed in place.
 */
@Composable
private fun NetworkRow(cfg: ClumsyConfig, onOpen: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scenario by ScenarioRunner.state.collectAsState()
    val saved by SavedProfiles.list.collectAsState()
    val preset = NetProfiles.match(cfg)
    val mine = if (preset == null) saved.firstOrNull { it.matches(cfg) } else null
    val custom = scenario == null && preset == null && mine == null
    var naming by remember { mutableStateOf(false) }
    LaunchedEffect(custom) { if (!custom) naming = false }
    val shape = RoundedCornerShape(8.dp)
    BoxWithConstraints {
    val labelW = rackLabelWidth(maxWidth)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("NETWORK", style = Hw.Label, modifier = Modifier.width(labelW), maxLines = 1)
        if (naming) {
            ValueField(null, "", "", { t ->
                val n = t.trim()
                val err = profileNameError(n)
                when {
                    n.isEmpty() -> { naming = false; true }
                    err != null -> { TopToast.show(err, ToastType.WARNING); false }
                    else -> {
                        Settings.saveProfile(context, n, cfg)
                        TopToast.show("Saved as \"$n\"", ToastType.SUCCESS)
                        naming = false
                        true
                    }
                }
            }, Modifier.weight(1f), text = true, placeholder = "profile name", autoEdit = true)
        } else Column(
            Modifier
                .weight(1f)
                .background(Hw.Field, shape)
                .clickable(onClick = onOpen)
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            val s = scenario
            if (s != null) {
                Text("▶ ${s.name}", color = Hw.Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${s.index + 1}/${s.total} · ${s.step} · ${countdown(s.stepEndsAt)}",
                    style = Hw.Counter, maxLines = 2, overflow = TextOverflow.Ellipsis)
            } else {
                val name = preset?.name ?: mine?.name ?: "Custom"
                Text(name, color = if ((preset != null && preset.key != "off") || mine != null) Hw.Accent else Hw.Text,
                    fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (cfg.ipv4Only) Text("IPv4 only", style = Hw.Label, maxLines = 1)
            }
        }
        if (custom) {
            HwKey(if (naming) "CANCEL" else "SAVE", false, { naming = !naming },
                height = 28.dp, led = false, fontSize = 9.sp, hPad = 8.dp)
        }
        IconKey(HwIcon.LIST, "Network presets, events and scenarios", scenario != null, onOpen)
    }
    }
}

/** Why [name] cannot name a saved profile, or null when it can (blank is not checked). */
fun profileNameError(name: String): String? = when {
    name.length > 40 -> "40 characters at most"
    NetProfiles.byKey(name) != null || name.contains(',') || name.contains(':') -> "Pick another name"
    else -> null
}

/** "12s left", refreshed while shown. */
@Composable
fun countdown(endsAt: Long): String {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(endsAt) {
        while (true) { now = System.currentTimeMillis(); delay(250) }
    }
    val s = ((endsAt - now).coerceAtLeast(0) + 999) / 1000
    return "${s}s left"
}

/** Packet capture: a record key and the captures page (CapturesPage). */
@Composable
fun CaptureRow(running: Boolean, onOpen: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val rec by Capture.state.collectAsState()
    val r = rec
    BoxWithConstraints {
    val labelW = rackLabelWidth(maxWidth)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("CAPTURE", style = Hw.Label, modifier = Modifier.width(labelW), maxLines = 1)
        Text(
            when {
                r != null -> "● REC ${formatSize(r.bytes)} · ${r.packets} pkts"
                running -> "not recording"
                else -> "start the VPN to record"
            },
            color = if (r != null) Hw.Danger else Hw.TextDim, style = Hw.Counter.copy(fontSize = 11.sp),
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        IconKey(if (r != null) HwIcon.STOP else HwIcon.REC, if (r != null) "Stop recording" else "Record a pcap",
            r != null, { if (r != null) Capture.stop() else if (running) Capture.start(context.filesDir) })
        IconKey(HwIcon.LIST, "Saved captures", false, onOpen)
    }
    }
}

fun formatSize(b: Long): String = when {
    b >= 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
    b >= 1024 -> "${b / 1024} KB"
    else -> "$b B"
}

/** Name key, IN / OUT keys, values; throttle and tamper add one option key underneath. */
@Composable
private fun FunctionRow(fn: Fn, cfg: ClumsyConfig, hits: Long, update: (ClumsyConfig) -> Unit, modifier: Modifier) {
    val sw = cfg.sw(fn)
    val on = sw.enabled
    // Blink the LED when the function has acted on packets since the last poll.
    var lastHits by remember { mutableStateOf(hits) }
    var flash by remember { mutableStateOf(false) }
    LaunchedEffect(hits) {
        if (hits > lastHits && on) { flash = true; delay(160); flash = false }
        lastHits = hits
    }
    BoxWithConstraints(modifier) {
    // Values sit right of the keys when they fit, else on a line of their own underneath.
    val keyW = rackLabelWidth(maxWidth)
    val count = if (fn in TWO_VALUES) 2 else 1
    // Room for "15000 ±ms" or "99999 ↓KB/s" at the current font size.
    val minValue = (if (fn == Fn.BANDWIDTH) 84.dp else 62.dp) * LocalDensity.current.fontScale.coerceAtLeast(1f)
    val inline = maxWidth - keyW - 40.dp - 46.dp - 20.dp >= minValue * count + 6.dp * (count - 1)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable
        fun RowScope.Values() {
            val m = Modifier.weight(1f)
            when (fn) {
                Fn.LAG -> {
                    IntValue(cfg.lagMs, "ms", 0..15000, on, m) { update(cfg.copy(lagMs = it)) }
                    IntValue(cfg.lagJitterMs, "±ms", 0..15000, on, m) { update(cfg.copy(lagJitterMs = it)) }
                }
                Fn.DROP -> PctValue(cfg.dropChance, on, m) { update(cfg.copy(dropChance = it)) }
                Fn.THROTTLE -> {
                    IntValue(cfg.throttleFrameMs, "ms", 0..1000, on, m) { update(cfg.copy(throttleFrameMs = it)) }
                    PctValue(cfg.throttleChance, on, m) { update(cfg.copy(throttleChance = it)) }
                }
                Fn.DUPLICATE -> {
                    IntValue(cfg.dupCount, "×", 2..50, on, m) { update(cfg.copy(dupCount = it)) }
                    PctValue(cfg.dupChance, on, m) { update(cfg.copy(dupChance = it)) }
                }
                Fn.OOD -> PctValue(cfg.oodChance, on, m) { update(cfg.copy(oodChance = it)) }
                Fn.TAMPER -> PctValue(cfg.tamperChance, on, m) { update(cfg.copy(tamperChance = it)) }
                Fn.RESET -> PctValue(cfg.resetChance, on, m) { update(cfg.copy(resetChance = it)) }
                Fn.BANDWIDTH -> {
                    IntValue(cfg.bandwidthKBps, "↓KB/s", 0..99999, on && sw.inbound, m) { update(cfg.copy(bandwidthKBps = it)) }
                    IntValue(cfg.bandwidthUpKBps, "↑KB/s", 0..99999, on && sw.outbound, m) { update(cfg.copy(bandwidthUpKBps = it)) }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HwKey(SHORT_TITLE[fn] ?: fn.title.uppercase(), on, { update(cfg.with(fn, sw.copy(enabled = !on))) },
                Modifier.width(keyW),
                flash = flash, fontSize = 10.sp, hPad = 10.dp, alignStart = true)
            HwKey("IN", on && sw.inbound, { update(cfg.with(fn, sw.copy(inbound = !sw.inbound))) },
                Modifier.width(40.dp), led = false, armed = sw.inbound, fontSize = 10.sp, hPad = 0.dp)
            HwKey("OUT", on && sw.outbound, { update(cfg.with(fn, sw.copy(outbound = !sw.outbound))) },
                Modifier.width(46.dp), led = false, armed = sw.outbound, fontSize = 10.sp, hPad = 0.dp)
            if (inline) {
                Spacer(Modifier.width(2.dp))
                Values()
            }
        }
        if (!inline) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) { Values() }
        }
        val option: Pair<String, Boolean>? = when (fn) {
            Fn.THROTTLE -> "DROP THROTTLED" to cfg.throttleDrop
            Fn.TAMPER -> "REDO CHECKSUM" to cfg.tamperChecksum
            else -> null
        }
        if (option != null) {
            Row(Modifier.padding(start = if (inline) keyW + 6.dp else 0.dp)) {
                HwKey(option.first, on && option.second, {
                    update(if (fn == Fn.THROTTLE) cfg.copy(throttleDrop = !cfg.throttleDrop)
                    else cfg.copy(tamperChecksum = !cfg.tamperChecksum))
                }, height = 24.dp, led = false, armed = option.second, fontSize = 9.sp, hPad = 10.dp)
            }
        }
    }
    }
}

private val TWO_VALUES = setOf(Fn.LAG, Fn.THROTTLE, Fn.DUPLICATE, Fn.BANDWIDTH)

/** Width of the name key and of the NETWORK / CAPTURE labels: narrower on a narrow screen. */
fun rackLabelWidth(rowWidth: Dp): Dp = if (rowWidth < 300.dp) 88.dp else 112.dp

private val SHORT_TITLE = mapOf(Fn.OOD to "OUT OF ORDER", Fn.RESET to "TCP RST")

@Composable
private fun IntValue(value: Int, unit: String, range: IntRange, enabled: Boolean, modifier: Modifier, onValid: (Int) -> Unit) {
    ValueField(null, value.toString(), unit, { t ->
        t.toIntOrNull()?.takeIf { it in range }?.also(onValid) != null
    }, modifier, enabled = enabled)
}

@Composable
private fun PctValue(value: Double, enabled: Boolean, modifier: Modifier, onValid: (Double) -> Unit) {
    val shown = if (value % 1.0 == 0.0) value.toInt().toString() else "%.1f".format(value)
    ValueField(null, shown, "%", { t ->
        t.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }?.also(onValid) != null
    }, modifier, decimal = true, enabled = enabled)
}
