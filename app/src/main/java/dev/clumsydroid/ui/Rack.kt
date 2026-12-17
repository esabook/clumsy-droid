package dev.clumsydroid.ui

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
import dev.clumsydroid.impair.FilterPresets
import dev.clumsydroid.impair.NetProfiles
import dev.clumsydroid.impair.Hosts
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
 * is not applied; the reason shows underneath until the next edit.
 */
@Composable
fun FilterField(cfg: ClumsyConfig, update: (ClumsyConfig) -> Unit, label: String? = "Filter") {
    var error by remember { mutableStateOf<String?>(null) }
    var presets by remember { mutableStateOf(false) }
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
            }, Modifier.weight(1f), text = true, placeholder = "all traffic · e.g. udp port 7777, host api.example.com")
            IconKey(HwIcon.LIST, "Filter presets", presets, { presets = !presets })
        }
        error?.let {
            Spacer(Modifier.height(3.dp))
            Text(it, color = Hw.Danger, fontSize = 10.sp, fontFamily = Hw.Mono)
        }
        if (presets) {
            Spacer(Modifier.height(6.dp))
            PresetList(cfg.filter) { f ->
                error = null
                presets = false
                update(cfg.copy(filter = f))
            }
        }
    }
}

/** Ready-made filters, then hosts the target has just talked to (DNS and TLS SNI). */
@Composable
private fun PresetList(current: String, pick: (String) -> Unit) {
    val hosts = remember { Hosts.recent() }
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp)
            .background(Hw.Field, shape)
            .border(1.dp, Hw.PanelEdge, shape)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
    ) {
        for (p in FilterPresets.all) PresetRow(p.name, p.filter.ifEmpty { "(no filter)" }, p.filter == current) { pick(p.filter) }
        Text(
            if (hosts.isEmpty()) "SEEN HOSTS · none yet: use the app while running" else "SEEN HOSTS",
            style = Hw.Label,
            modifier = Modifier.padding(start = 10.dp, top = 10.dp, bottom = 4.dp),
        )
        for (h in hosts) {
            val f = "host $h"
            PresetRow(h, f, f == current) { pick(f) }
        }
    }
}

@Composable
private fun PresetRow(name: String, expr: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = if (selected) Hw.Accent else Hw.Text, fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(expr, style = Hw.Label.copy(fontFamily = Hw.Mono), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) Led(true, size = 6.dp)
    }
}

/** A network profile row, then all eight functions in clumsy's order, separated by dividers. */
@Composable
fun FunctionRack(cfg: ClumsyConfig, hits: List<Long>, update: (ClumsyConfig) -> Unit, gap: Int = 10) {
    Column {
        NetworkRow(cfg, update)
        for (fn in Fn.entries) {
            HorizontalDivider(color = Hw.Divider, thickness = 1.dp, modifier = Modifier.padding(vertical = gap.dp))
            FunctionRow(fn, cfg, hits[fn.ordinal], update, Modifier)
        }
    }
}

/**
 * Ready-made network conditions (NetProfiles). Picking one fills in Lag, Drop and Bandwidth below;
 * editing any of those afterwards makes it "Custom".
 */
@Composable
private fun NetworkRow(cfg: ClumsyConfig, update: (ClumsyConfig) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = NetProfiles.match(cfg)
    val shape = RoundedCornerShape(8.dp)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("NETWORK", style = Hw.Label, modifier = Modifier.width(112.dp))
            Column(
                Modifier
                    .weight(1f)
                    .background(Hw.Field, shape)
                    .clickable { open = !open }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(current?.name ?: "Custom", color = if (current != null && current.key != "off") Hw.Accent else Hw.Text,
                    fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(current?.summary ?: "set by the functions below", style = Hw.Label.copy(fontFamily = Hw.Mono),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconKey(HwIcon.LIST, "Network presets", open, { open = !open })
        }
        if (open) {
            Spacer(Modifier.height(6.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 300.dp)
                    .background(Hw.Field, shape)
                    .border(1.dp, Hw.PanelEdge, shape)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
            ) {
                for (p in NetProfiles.all) PresetRow(p.name, p.summary, p === current) {
                    open = false
                    update(p.apply(cfg))
                }
            }
        }
    }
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
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HwKey(SHORT_TITLE[fn] ?: fn.title.uppercase(), on, { update(cfg.with(fn, sw.copy(enabled = !on))) },
                Modifier.width(112.dp), flash = flash, fontSize = 10.sp, hPad = 10.dp, alignStart = true)
            HwKey("IN", on && sw.inbound, { update(cfg.with(fn, sw.copy(inbound = !sw.inbound))) },
                Modifier.width(40.dp), led = false, armed = sw.inbound, fontSize = 10.sp, hPad = 0.dp)
            HwKey("OUT", on && sw.outbound, { update(cfg.with(fn, sw.copy(outbound = !sw.outbound))) },
                Modifier.width(46.dp), led = false, armed = sw.outbound, fontSize = 10.sp, hPad = 0.dp)
            Spacer(Modifier.width(2.dp))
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
        val option: Pair<String, Boolean>? = when (fn) {
            Fn.THROTTLE -> "DROP THROTTLED" to cfg.throttleDrop
            Fn.TAMPER -> "REDO CHECKSUM" to cfg.tamperChecksum
            else -> null
        }
        if (option != null) {
            Row(Modifier.padding(start = 118.dp)) {
                HwKey(option.first, on && option.second, {
                    update(if (fn == Fn.THROTTLE) cfg.copy(throttleDrop = !cfg.throttleDrop)
                    else cfg.copy(tamperChecksum = !cfg.tamperChecksum))
                }, height = 24.dp, led = false, armed = option.second, fontSize = 9.sp, hPad = 10.dp)
            }
        }
    }
}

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
