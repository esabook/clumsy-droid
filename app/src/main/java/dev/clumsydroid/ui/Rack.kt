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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
        // Like TARGET: tap the text to type a filter, CHANGE to pick a preset.
        ValueField(null, cfg.filter, "", { t ->
            error = Filter.check(t)
            if (error == null) update(cfg.copy(filter = Filter.normalize(t)))
            error == null
        }, Modifier.fillMaxWidth(), text = true, placeholder = "all traffic", height = 30.dp,
            hPad = 10.dp, fontSize = 13.sp, trailing = {
            Text("CHANGE", style = Hw.Label, modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClickLabel = "Filter presets", onClick = onPresets)
                .padding(vertical = 6.dp))
        })
        error?.let {
            Spacer(Modifier.height(3.dp))
            Text(it, color = Hw.Danger, fontSize = 10.sp)
        }
    }
}

/**
 * The preset row, then all eight functions in clumsy's order. Each function is one line
 * (switch, icon, name, direction, values); tapping it opens its settings underneath. One row is
 * open at a time.
 */
@Composable
fun FunctionRack(cfg: ClumsyConfig, hits: List<Long>, update: (ClumsyConfig) -> Unit, onNetwork: () -> Unit, gap: Int = 10) {
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    Column {
        NetworkRow(cfg, onNetwork)
        Spacer(Modifier.height((gap / 2).dp))
        for (fn in Fn.entries) {
            HorizontalDivider(color = Hw.Divider, thickness = 1.dp)
            FunctionRow(fn, cfg, hits[fn.ordinal], update, expanded = open == fn.name,
                onExpand = { open = if (open == fn.name) null else fn.name })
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
        Text("PRESET", style = Hw.Label, modifier = Modifier.width(labelW), maxLines = 1)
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
        } else Row(
            Modifier
                .weight(1f)
                .heightIn(min = 36.dp)
                .background(Hw.Field, shape)
                .clickable(onClickLabel = "Choose a preset", onClick = onOpen)
                .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
        Column(Modifier.weight(1f)) {
            val s = scenario
            if (s != null) {
                Text((if (s.paused) "⏸ " else "▶ ") + s.name + (if (s.loops > 1) " · loop ${s.loop + 1}/${s.loops}" else ""),
                    color = Hw.Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Step ${s.index + 1}/${s.total} · ${s.step} · ${scenarioLeft(s)}",
                    style = Hw.Counter, maxLines = 2, overflow = TextOverflow.Ellipsis)
                s.next?.let { Text("Next: $it", style = Hw.Label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            } else {
                val name = preset?.name ?: mine?.name ?: "Custom"
                Text(name, color = if ((preset != null && preset.key != "off") || mine != null) Hw.Accent else Hw.Text,
                    fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (cfg.ipv4Only) Text("IPv4 only", style = Hw.Label, maxLines = 1)
            }
        }
            HwGlyph(HwIcon.CHEVRON_DOWN, Hw.TextDim, 18.dp)
        }
        if (custom) {
            HwKey(if (naming) "CANCEL" else "SAVE", false, { naming = !naming },
                height = 28.dp, led = false, fontSize = 9.sp, hPad = 8.dp)
        }
    }
    }
}

/** Why [name] cannot name a saved profile, or null when it can (blank is not checked). */
fun profileNameError(name: String): String? = when {
    name.length > 40 -> "40 characters at most"
    NetProfiles.byKey(name) != null || name.any { it in ",:=" } -> "Pick another name"
    else -> null
}

/** Packet capture: a record key and the captures page (CapturesPage). */
@Composable
fun CaptureRow(running: Boolean, onOpen: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val rec by Capture.state.collectAsState()
    val auto by Settings.autoRecord.collectAsState()
    val r = rec
    BoxWithConstraints {
    val labelW = rackLabelWidth(maxWidth)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("CAPTURE", style = Hw.Label, modifier = Modifier.width(labelW), maxLines = 1)
        // Nothing to say while idle: the REC key says it.
        val status = when {
            // Short enough for one line beside the keys; the STOP key already says it records.
            r != null && !running -> "● waits for the VPN"
            r != null -> "● ${formatSize(r.bytes)} · ${r.packets} pkt"
            auto && !running -> "records every session"
            else -> null
        }
        if (status != null) Text(
            status,
            color = if (r != null) Hw.Danger else Hw.Accent, style = Hw.Counter.copy(fontSize = 11.sp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        ) else Spacer(Modifier.weight(1f))
        RecKey()
        IconKey(HwIcon.LIST, "Saved captures", false, onOpen, size = 30.dp)
    }
    }
}

/** Record / stop a packet capture: the same key on Home and on Traffic. */
@Composable
fun RecKey() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val rec by Capture.state.collectAsState()
    // Styled like the VPN's START / STOP key: bold label, a lit face with its LED while on.
    if (rec != null) HwKey("STOP", true, { Capture.stop() }, bold = true)
    else HwKey("REC", false, { Capture.start(context.filesDir) }, bold = true, icon = HwIcon.REC,
        iconColor = Hw.Danger, iconSize = 10.dp)
}

fun formatSize(b: Long): String = when {
    b >= 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
    b >= 1024 -> "${b / 1024} KB"
    else -> "$b B"
}

/** One function: a single line, and its settings underneath while [expanded]. */
@Composable
private fun FunctionRow(fn: Fn, cfg: ClumsyConfig, hits: Long, update: (ClumsyConfig) -> Unit,
                        expanded: Boolean, onExpand: () -> Unit) {
    val sw = cfg.sw(fn)
    val on = sw.enabled
    // Blink the switch's dot when the function has acted on packets since the last poll.
    var lastHits by remember { mutableStateOf(hits) }
    var flash by remember { mutableStateOf(false) }
    LaunchedEffect(hits) {
        if (hits > lastHits && on) { flash = true; delay(160); flash = false }
        lastHits = hits
    }
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .then(if (expanded) Modifier.background(Hw.Field.copy(alpha = 0.45f), shape) else Modifier)
            .animateContentSize(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(shape)
                .clickable(onClickLabel = if (expanded) "Close ${fn.title}" else "Open ${fn.title}", onClick = onExpand)
                .padding(start = 2.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HwSwitch(on, flash, "${fn.title} on") { update(cfg.with(fn, sw.copy(enabled = !on))) }
            HwGlyph(FN_ICON.getValue(fn), if (on) Hw.Text else Hw.TextDim, 18.dp)
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(SHORT_TITLE[fn] ?: fn.title, color = Hw.Text, fontSize = 13.sp,
                    fontWeight = if (expanded) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                InfoTip(fn)
            }
            if (!expanded) {
                // Off: a light grey, so green (on) stands out at a glance.
                DirectionGlyph(sw, if (on) Hw.Accent else Hw.TextDim.copy(alpha = 0.4f))
                Text(summary(fn, cfg), style = Hw.Number.copy(color = if (on) Hw.Text else Hw.TextDim),
                    maxLines = 1, softWrap = false)
            }
            HwGlyph(if (expanded) HwIcon.CHEVRON_UP else HwIcon.CHEVRON_DOWN, Hw.TextDim, 16.dp)
        }
        if (expanded) {
            Column(
                Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("DIRECTION", style = Hw.Label, maxLines = 1, modifier = Modifier.padding(end = 2.dp))
                    HwKey("INBOUND", on && sw.inbound, { update(cfg.with(fn, sw.copy(inbound = !sw.inbound))) },
                        Modifier.weight(1f), height = 32.dp, led = false, armed = sw.inbound, fontSize = 10.sp, hPad = 0.dp, icon = HwIcon.ARROW_DOWN)
                    HwKey("OUTBOUND", on && sw.outbound, { update(cfg.with(fn, sw.copy(outbound = !sw.outbound))) },
                        Modifier.weight(1f), height = 32.dp, led = false, armed = sw.outbound, fontSize = 10.sp, hPad = 0.dp, icon = HwIcon.ARROW_UP)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val m = Modifier.weight(1f)
                    when (fn) {
                        Fn.LAG -> {
                            IntValue("Delay", cfg.lagMs, "ms", 0..15000, true, m) { update(cfg.copy(lagMs = it)) }
                            IntValue("Jitter", cfg.lagJitterMs, "±ms", 0..15000, true, m) { update(cfg.copy(lagJitterMs = it)) }
                        }
                        Fn.DROP -> PctValue("Chance", cfg.dropChance, true, m) { update(cfg.copy(dropChance = it)) }
                        Fn.THROTTLE -> {
                            IntValue("Frame", cfg.throttleFrameMs, "ms", 0..1000, true, m) { update(cfg.copy(throttleFrameMs = it)) }
                            PctValue("Chance", cfg.throttleChance, true, m) { update(cfg.copy(throttleChance = it)) }
                        }
                        Fn.DUPLICATE -> {
                            IntValue("Copies", cfg.dupCount, "×", 2..50, true, m) { update(cfg.copy(dupCount = it)) }
                            PctValue("Chance", cfg.dupChance, true, m) { update(cfg.copy(dupChance = it)) }
                        }
                        Fn.OOD -> PctValue("Chance", cfg.oodChance, true, m) { update(cfg.copy(oodChance = it)) }
                        Fn.TAMPER -> PctValue("Chance", cfg.tamperChance, true, m) { update(cfg.copy(tamperChance = it)) }
                        Fn.RESET -> PctValue("Chance", cfg.resetChance, true, m) { update(cfg.copy(resetChance = it)) }
                        Fn.BANDWIDTH -> {
                            IntValue("Download", cfg.bandwidthKBps, "KB/s", 0..99999, true, m) { update(cfg.copy(bandwidthKBps = it)) }
                            IntValue("Upload", cfg.bandwidthUpKBps, "KB/s", 0..99999, true, m) { update(cfg.copy(bandwidthUpKBps = it)) }
                        }
                    }
                }
                val option: Pair<String, Boolean>? = when (fn) {
                    Fn.THROTTLE -> "Drop throttled" to cfg.throttleDrop
                    Fn.TAMPER -> "Redo checksum" to cfg.tamperChecksum
                    else -> null
                }
                if (option != null) {
                    val toggle = {
                        update(if (fn == Fn.THROTTLE) cfg.copy(throttleDrop = !cfg.throttleDrop)
                        else cfg.copy(tamperChecksum = !cfg.tamperChecksum))
                    }
                    Row(
                        Modifier.clip(shape).clickable(onClick = toggle).padding(end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HwSwitch(option.second, false, option.first, onToggle = toggle)
                        Text(option.first, color = Hw.Text, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

/**
 * On/off switch. While on, a dot on the knob is the function's activity lamp: it blinks
 * ([flash]) when packets were hit.
 */
@Composable
fun HwSwitch(on: Boolean, flash: Boolean, label: String, onToggle: () -> Unit) {
    val p = LocalHw.current
    Box(
        Modifier
            .size(width = 44.dp, height = 36.dp)
            .clip(RoundedCornerShape(18.dp))
            .toggleable(value = on, role = Role.Switch, onValueChange = { onToggle() })
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(width = 34.dp, height = 20.dp)
                .background(if (on) p.keyOn else if (p.isDark) p.keyEdge else p.divider, RoundedCornerShape(10.dp))
                .padding(2.dp),
            contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(Modifier.size(16.dp).background(Color.White, CircleShape), contentAlignment = Alignment.Center) {
                if (on) Box(
                    Modifier
                        .size(if (flash) 10.dp else 8.dp)
                        .background(if (flash) (if (p.isDark) p.ledOn else p.ledFlash) else p.keyOn, CircleShape)
                )
            }
        }
    }
}

/** Which way a function acts: both, in only, out only, or neither. */
@Composable
private fun DirectionGlyph(sw: dev.clumsydroid.impair.FnSwitch, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = when {
                sw.inbound && sw.outbound -> "inbound and outbound"
                sw.inbound -> "inbound"
                sw.outbound -> "outbound"
                else -> "no direction"
            }
        }) {
        when {
            sw.inbound && sw.outbound -> HwGlyph(HwIcon.ARROW_UP_DOWN, color, 18.dp)
            sw.inbound -> { HwGlyph(HwIcon.ARROW_DOWN, color, 18.dp); Text("in", color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium) }
            sw.outbound -> { HwGlyph(HwIcon.ARROW_UP, color, 18.dp); Text("out", color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium) }
            else -> Text("–", color = color, fontSize = 13.sp)
        }
    }
}

/**
 * ⓘ next to a function's name: a bubble that explains the function and each of its settings,
 * terms in green. Tapping outside (or ⓘ again) closes it.
 */
@Composable
private fun InfoTip(fn: Fn) {
    val title = SHORT_TITLE[fn] ?: fn.title
    InfoTip("About ${fn.title}", FN_HELP.getValue(fn) + DIRECTION_HELP, setOf(fn.title, title))
}

/**
 * ⓘ that opens a bubble centred under it: one line per (term, text), the term in the accent.
 * Terms in [titles] take " — ", the rest ": ".
 */
@Composable
fun InfoTip(label: String, lines: List<Pair<String, String>>, titles: Set<String> = emptySet()) {
    var shown by remember { mutableStateOf(false) }
    var closedAt by remember { mutableStateOf(0L) }
    val p = LocalHw.current
    val inActivity = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current != null
    Box {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .clickable(onClickLabel = label) {
                    // A tap on ⓘ while open first closes it as an outside tap: don't reopen.
                    if (System.currentTimeMillis() - closedAt > 300) shown = !shown
                },
            contentAlignment = Alignment.Center,
        ) { HwGlyph(HwIcon.INFO, if (shown) Hw.Accent else Hw.TextDim, 16.dp) }
        if (shown) {
            val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
            Popup(
                popupPositionProvider = remember(gap) { CenteredBelow(gap) },
                onDismissRequest = { shown = false; closedAt = System.currentTimeMillis() },
                // Focusable in the app: an outside tap only closes it, and so does Back. The floating
                // panel's window can't hand focus over, so there it stays passive.
                properties = PopupProperties(focusable = inActivity, dismissOnClickOutside = true),
            ) {
                Column(
                    Modifier
                        .widthIn(max = 340.dp)
                        .padding(horizontal = 16.dp)
                        .background(if (p.isDark) Color(0xFF232A24) else Color(0xFFF4FAF6), RoundedCornerShape(10.dp))
                        .border(1.dp, p.accent.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for ((term, text) in lines) {
                        Text(buildAnnotatedString {
                            withStyle(SpanStyle(color = p.accent, fontWeight = FontWeight.Medium)) { append(term) }
                            append(if (term in titles) " — " else ": ")
                            append(text)
                        }, color = Hw.Text, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                }
            }
        }
    }
}

private fun pct(v: Double) = if (v % 1.0 == 0.0) v.toInt().toString() else "%.1f".format(v)

/** The values of a collapsed row, short: "300 ±50 ms", "30 ms 10%", "10/10 KB/s" (down/up). */
private fun summary(fn: Fn, c: ClumsyConfig): String = when (fn) {
    Fn.LAG -> if (c.lagJitterMs > 0) "${c.lagMs} ±${c.lagJitterMs} ms" else "${c.lagMs} ms"
    Fn.DROP -> "${pct(c.dropChance)}%"
    Fn.THROTTLE -> "${c.throttleFrameMs} ms ${pct(c.throttleChance)}%"
    Fn.DUPLICATE -> "${c.dupCount}× ${pct(c.dupChance)}%"
    Fn.OOD -> "${pct(c.oodChance)}%"
    Fn.TAMPER -> "${pct(c.tamperChance)}%"
    Fn.RESET -> "${pct(c.resetChance)}%"
    Fn.BANDWIDTH -> {
        val sw = c.sw(fn)
        // Download first: the direction icon before it says which values these are.
        listOfNotNull(if (sw.inbound) "${c.bandwidthKBps}" else null, if (sw.outbound) "${c.bandwidthUpKBps}" else null)
            .joinToString("/").ifEmpty { "–" } + " KB/s"
    }
}

private val FN_ICON = mapOf(
    Fn.LAG to HwIcon.TIMER, Fn.DROP to HwIcon.BAN, Fn.THROTTLE to HwIcon.GAUGE, Fn.DUPLICATE to HwIcon.COPY,
    Fn.OOD to HwIcon.SHUFFLE, Fn.TAMPER to HwIcon.ZAP, Fn.RESET to HwIcon.ROTATE, Fn.BANDWIDTH to HwIcon.ACTIVITY,
)

/**
 * Places a popup centred across the window, just under its anchor (above it when there is no
 * room underneath), so a bubble from a name near the edge does not hug that edge.
 */
private class CenteredBelow(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize,
                                   layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = ((windowSize.width - popupContentSize.width) / 2).coerceAtLeast(0)
        val below = anchorBounds.bottom + gap
        val y = if (below + popupContentSize.height <= windowSize.height) below
            else (anchorBounds.top - gap - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(x, y)
    }
}

/** What ⓘ says: the function first, then each of its settings. */
private val FN_HELP: Map<Fn, List<Pair<String, String>>> = mapOf(
    Fn.LAG to listOf(
        "Lag" to "holds each packet before sending it on.",
        "Delay" to "how long each packet waits, in ms.",
        "Jitter" to "a random ± change to the delay per packet; packet order is kept.",
    ),
    Fn.DROP to listOf(
        "Drop" to "throws packets away at random. TCP sends them again, so the app sees stalls, not broken data.",
        "Chance" to "the share of packets dropped.",
    ),
    Fn.THROTTLE to listOf(
        "Throttle" to "holds packets for a while, then lets them through all at once.",
        "Frame" to "how long packets are held, in ms.",
        "Chance" to "how often a hold starts.",
        "Drop throttled" to "throws the held packets away instead of sending them.",
    ),
    Fn.DUPLICATE to listOf(
        "Duplicate" to "sends a packet more than once.",
        "Copies" to "how many times the packet is sent in total.",
        "Chance" to "the share of packets duplicated.",
    ),
    Fn.OOD to listOf(
        "Out of order" to "swaps a packet with the next one, so they arrive in the wrong order.",
        "Chance" to "the share of packets moved.",
    ),
    Fn.TAMPER to listOf(
        "Tamper" to "changes bytes in a packet's payload.",
        "Chance" to "the share of packets changed.",
        "Redo checksum" to "fixes the checksum so the damaged data reaches the app; without it the receiver throws the packet away.",
    ),
    Fn.RESET to listOf(
        "TCP RST" to "sets the reset flag on TCP packets, which ends the connection.",
        "Chance" to "the share of TCP packets reset.",
    ),
    Fn.BANDWIDTH to listOf(
        "Bandwidth" to "caps the speed. Packets wait in a queue; none are dropped.",
        "Download" to "the inbound cap, in KB/s.",
        "Upload" to "the outbound cap, in KB/s.",
    ),
)

private val DIRECTION_HELP = listOf(
    "Inbound" to "packets coming in to the app.",
    "Outbound" to "packets the app sends out.",
)

private val TWO_VALUES = setOf(Fn.LAG, Fn.THROTTLE, Fn.DUPLICATE, Fn.BANDWIDTH)

/** Width of the name key and of the PRESET / CAPTURE labels: narrower on a narrow screen. */
fun rackLabelWidth(rowWidth: Dp): Dp = if (rowWidth < 300.dp) 88.dp else 112.dp

private val SHORT_TITLE = mapOf(Fn.RESET to "TCP RST")

/** A number field; a value out of [range] is clamped to it, an empty one keeps the old value. */
@Composable
private fun IntValue(label: String, value: Int, unit: String, range: IntRange, enabled: Boolean, modifier: Modifier, onValid: (Int) -> Unit) {
    ValueField(label, value.toString(), unit, { t ->
        t.toLongOrNull()?.coerceIn(range.first.toLong(), range.last.toLong())?.toInt()?.also(onValid) != null
    }, modifier, enabled = enabled, height = 40.dp)
}

@Composable
private fun PctValue(label: String, value: Double, enabled: Boolean, modifier: Modifier, onValid: (Double) -> Unit) {
    ValueField(label, pct(value), "%", { t ->
        t.toDoubleOrNull()?.takeIf { !it.isNaN() }?.coerceIn(0.0, 100.0)?.also(onValid) != null
    }, modifier, decimal = true, enabled = enabled, height = 40.dp)
}
