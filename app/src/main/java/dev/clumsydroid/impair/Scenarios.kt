package dev.clumsydroid.impair

import org.json.JSONObject

import org.json.JSONArray

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Timed network changes: one-shot events ("offline for 10 s") and scenarios (a sequence of
 * network presets, e.g. 4G → offline → 4G for an elevator ride). While one runs, its step
 * replaces the functions through [Impairer.override]; the user's own settings are untouched and
 * come back when it ends or is cancelled.
 */
sealed interface Step {
    val ms: Long

    /** A built-in preset key (NetProfiles) or the name of a saved profile, for [ms]. */
    data class Network(val profile: String, override val ms: Long) : Step

    /** Values of its own (RTT, jitter, loss, speeds, as a preset has), for [ms]. */
    data class Values(val values: NetProfiles.Profile, override val ms: Long) : Step {
        override fun equals(other: Any?) = other is Values && other.ms == ms && other.values.text() == values.text()
        override fun hashCode() = values.text().hashCode() * 31 + ms.hashCode()
    }

    /** Reset every open connection at once, as when the device changes network. */
    data object Cut : Step {
        override val ms = 0L
    }
}

/** [steps] run [loops] times over (1 to [MAX_LOOPS]). */
class Scenario(val key: String, val name: String, val steps: List<Step>, val event: Boolean = false, val loops: Int = 1) {
    val summary: String get() = steps.joinToString(" → ") { it.label() }
    /** Planned running time, every loop included. */
    val totalMs: Long get() = steps.sumOf { it.ms } * loops

    companion object {
        const val MAX_LOOPS = 99
    }
}

fun Step.label(): String = when (this) {
    Step.Cut -> "cut connections"
    is Step.Network -> {
        val name = NetProfiles.byKey(profile)?.name?.substringBefore(" (")?.substringBefore(" /") ?: profile
        "$name ${secs(ms)}"
    }
    is Step.Values -> "${values.summary} ${secs(ms)}"
}

/** The key=value form of custom step values, e.g. `rtt=200/jitter=40/loss=1/down=750/up=250`. */
fun NetProfiles.Profile.text(): String = buildList {
    if (rttMs > 0) add("rtt=$rttMs")
    if (jitterMs > 0) add("jitter=$jitterMs")
    if (lossPct > 0) add("loss=" + (if (lossPct % 1.0 == 0.0) lossPct.toInt().toString() else lossPct.toString()))
    if (downKbps > 0) add("down=$downKbps")
    if (upKbps > 0) add("up=$upKbps")
}.joinToString("/").ifEmpty { "rtt=0" }

/** "1 min 50 s", "45 s", "1 h 05 min" for a planned duration. */
fun durationText(ms: Long): String {
    val s = (ms + 999) / 1000
    return when {
        s >= 3600 -> "%d h %02d min".format(java.util.Locale.ROOT, s / 3600, s % 3600 / 60)
        s >= 60 -> if (s % 60 == 0L) "${s / 60} min" else "%d min %02d s".format(java.util.Locale.ROOT, s / 60, s % 60)
        else -> "$s s"
    }
}

private fun secs(ms: Long) = if (ms % 1000 == 0L) "${ms / 1000}s" else "%.1fs".format(ms / 1000.0)

object Scenarios {
    private fun net(p: String, s: Int) = Step.Network(p, s * 1000L)

    val all = listOf(
        Scenario("offline-10s", "Offline for 10 s", listOf(net("offline", 10)), event = true),
        Scenario("2g-60s", "2G for 60 s", listOf(net("2g", 60)), event = true),
        Scenario("cut", "Cut all connections", listOf(Step.Cut), event = true),
        Scenario("elevator", "Elevator ride", listOf(net("4g", 20), net("offline", 15), net("4g", 20))),
        Scenario("tunnel", "Train through a tunnel", listOf(net("4g", 15), net("2g", 15), net("offline", 10), net("3g", 15))),
        Scenario("flaky-wifi", "Flaky Wi-Fi", listOf(net("weak-wifi", 10), net("busy-wifi", 10), net("offline", 5),
            net("busy-wifi", 10), net("weak-wifi", 10))),
        Scenario("handover", "Wi-Fi to mobile handover", listOf(net("weak-wifi", 10), Step.Cut, net("4g", 20))),
    )

    fun byKey(key: String): Scenario? = all.firstOrNull { it.key == key.trim().lowercase() }

    /** A built-in scenario by key, else one the user saved, by name (any case). */
    fun find(name: String): Scenario? = byKey(name) ?: SavedScenarios.byName(name)?.let { sv ->
        parseSteps(sv.steps) { }?.let { Scenario(sv.name, sv.name, it, loops = sv.loops) }
    }

    /**
     * Custom step values: `rtt=<ms>/jitter=<ms>/loss=<pct>/down=<kbps>/up=<kbps>`, any of them,
     * with a preset's meaning (round trip, split over both directions). Null with [error] set.
     */
    fun parseValues(text: String, error: (String) -> Unit): NetProfiles.Profile? {
        var rtt = 0; var jitter = 0; var loss = 0.0; var down = 0; var up = 0
        for (part in text.split('/').map { it.trim() }.filter { it.isNotEmpty() }) {
            val k = part.substringBefore('=').trim().lowercase()
            val v = part.substringAfter('=', "").trim()
            fun int(max: Int): Int? = v.toIntOrNull()?.takeIf { it in 0..max }
            when (k) {
                "rtt" -> rtt = int(30_000) ?: run { error("rtt: 0 to 30000 ms"); return null }
                "jitter" -> jitter = int(30_000) ?: run { error("jitter: 0 to 30000 ms"); return null }
                "loss" -> loss = v.toDoubleOrNull()?.takeIf { it in 0.0..100.0 } ?: run { error("loss: 0 to 100 %"); return null }
                "down" -> down = int(10_000_000) ?: run { error("down: 0 to 10000000 kbps"); return null }
                "up" -> up = int(10_000_000) ?: run { error("up: 0 to 10000000 kbps"); return null }
                else -> { error("unknown value '$k': use rtt, jitter, loss, down, up"); return null }
            }
        }
        return NetProfiles.Profile("custom", "Custom", downKbps = down, upKbps = up, rttMs = rtt, jitterMs = jitter, lossPct = loss)
    }

    /**
     * Parses ad-hoc steps from adb, e.g. `4g:10,offline:5,cut,3g:7.5` (preset or saved profile
     * name, then seconds). Returns null with [error] set when something is wrong.
     */
    fun parseSteps(text: String, error: (String) -> Unit): List<Step>? {
        val out = mutableListOf<Step>()
        for (raw in text.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            if (raw.lowercase() == "cut") { out += Step.Cut; continue }
            val name = raw.substringBeforeLast(':', "").trim()
            val s = raw.substringAfterLast(':').trim().toDoubleOrNull()
            if (name.isEmpty() || s == null || s <= 0 || s > 86400) {
                error("step '$raw': use <profile>:<seconds>, rtt=<ms>/loss=<pct>/...:<seconds> or cut"); return null
            }
            if ('=' in name) {
                var e: String? = null
                val v = parseValues(name) { e = it } ?: run { error("step '$raw': $e"); return null }
                out += Step.Values(v, (s * 1000).toLong())
                continue
            }
            if (NetProfiles.byKey(name) == null && SavedProfiles.byName(name) == null) {
                error("step '$raw': unknown profile '$name'"); return null
            }
            out += Step.Network(NetProfiles.byKey(name)?.key ?: name, (s * 1000).toLong())
        }
        if (out.isEmpty()) { error("no steps"); return null }
        return out
    }

    /** The functions for one step, on top of [base] (its filter is kept). */
    fun configFor(step: Step, base: ClumsyConfig): ClumsyConfig = when (step) {
        is Step.Network -> NetProfiles.byKey(step.profile)?.apply(base)
            ?: SavedProfiles.byName(step.profile)?.applyTo(base)
            ?: base
        is Step.Values -> step.values.apply(base)
        Step.Cut -> base
    }
}

/**
 * Scenarios the user saved: a name and steps in the same text form as adb's `steps=`, kept as
 * text so a step naming a saved profile follows that profile. Persisted by Settings.
 */
object SavedScenarios {
    class Saved(val name: String, val steps: String, val loops: Int = 1)

    private val _list = MutableStateFlow<List<Saved>>(emptyList())
    val list: StateFlow<List<Saved>> = _list

    fun byName(name: String): Saved? = _list.value.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    /** Why [name] cannot be used, or null. */
    fun badName(name: String): String? = when {
        name.isBlank() -> "give it a name"
        name.length > 40 -> "40 characters at most"
        Scenarios.byKey(name) != null || name.any { it in ",:=" } -> "pick another name"
        else -> null
    }

    /**
     * Parses `name = 4g:10, offline:5, cut` and saves it, replacing one of the same name.
     * Returns an error message, or null when it was saved.
     */
    fun putText(text: String): String? {
        val name = text.substringBefore('=', "").trim()
        val steps = text.substringAfter('=', "").trim()
        if (!text.contains('=')) return "write it as: name = 4g:10, offline:5, cut"
        badName(name)?.let { return it }
        var err: String? = null
        val parsed = Scenarios.parseSteps(steps) { err = it } ?: return err
        put(name, parsed.joinToString(",") { it.text() })
        return null
    }

    /** Saves [steps] (adb's text form) run [loops] times; returns an error message, or null. */
    fun putSteps(name: String, steps: List<Step>, loops: Int): String? {
        badName(name)?.let { return it }
        if (steps.isEmpty()) return "add at least one step"
        if (loops !in 1..Scenario.MAX_LOOPS) return "loops: 1 to ${Scenario.MAX_LOOPS}"
        put(name, steps.joinToString(",") { it.text() }, loops)
        return null
    }

    fun put(name: String, steps: String, loops: Int = 1): List<Saved> {
        val n = name.trim()
        _list.value = _list.value.filterNot { it.name.equals(n, ignoreCase = true) } + Saved(n, steps, loops)
        return _list.value
    }

    fun remove(name: String): List<Saved> {
        _list.value = _list.value.filterNot { it.name == name }
        return _list.value
    }

    fun set(list: List<Saved>) {
        _list.value = list
    }

    fun merge(current: List<Saved>, incoming: List<Saved>): List<Saved> {
        var list = current
        for (s in incoming) list = list.filterNot { it.name.equals(s.name, ignoreCase = true) } + s
        return list
    }

    fun toJson(list: List<Saved> = _list.value): JSONArray = JSONArray().apply {
        list.forEach { put(JSONObject().put("name", it.name).put("steps", it.steps).put("loops", it.loops)) }
    }

    fun fromJson(a: JSONArray?): List<Saved> = buildList {
        if (a == null) return@buildList
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val steps = o.optString("steps").trim()
            if (badName(name) != null || steps.isEmpty()) continue
            add(Saved(name, steps, o.optInt("loops", 1).coerceIn(1, Scenario.MAX_LOOPS)))
        }
    }.distinctBy { it.name.lowercase() }
}

/** A step in the text form [Scenarios.parseSteps] reads. */
fun Step.text(): String {
    fun secs() = if (ms % 1000 == 0L) "${ms / 1000}" else "%.1f".format(java.util.Locale.ROOT, ms / 1000.0)
    return when (this) {
        is Step.Network -> profile + ":" + secs()
        is Step.Values -> values.text() + ":" + secs()
        Step.Cut -> "cut"
    }
}

/**
 * Runs one scenario at a time: every step, [Scenario.loops] times over. While Clumsy is paused the
 * countdown stands still; [next] cuts the current step short. Each run seeds the random choices
 * of the pipelines ([Impairer.reseed]), so the same seed repeats the same loss and jitter decisions
 * for the same traffic; [again] repeats the last run with its seed.
 */
object ScenarioRunner {
    class State(
        val name: String,
        val index: Int,
        val total: Int,
        val step: String,
        /** System.currentTimeMillis() when the current step ends; moves on while paused. */
        val stepEndsAt: Long,
        val loop: Int = 0,
        val loops: Int = 1,
        /** The step after this one, null at the very end. */
        val next: String? = null,
        val paused: Boolean = false,
        /** Left of the current step when this state was made (the countdown while paused). */
        val stepLeftMs: Long = 0,
        /** Left of the steps after this one, every loop included. */
        val afterMs: Long = 0,
        val seed: Long = 0,
    ) {
        fun stepLeft(now: Long = System.currentTimeMillis()) = if (paused) stepLeftMs else (stepEndsAt - now).coerceAtLeast(0)
        fun totalLeft(now: Long = System.currentTimeMillis()) = stepLeft(now) + afterMs
    }

    /** What [again] repeats. */
    class Run(val name: String, val steps: List<Step>, val loops: Int, val seed: Long)

    private const val TICK_MS = 100L

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state

    private val _last = MutableStateFlow<Run?>(null)
    val last: StateFlow<Run?> = _last

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val skip = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Called for a Cut step; the VPN service resets the connections. */
    @Volatile
    var onCut: () -> Unit = {}

    /** Bumped by every start and cancel, so a cancelled run never clears its successor's state. */
    private var generation = 0L

    /**
     * Starts [steps] [loops] times, replacing any running scenario; [seed] null takes a new one
     * (or the fixed seed, see [Impairer.newSeed]). The first step is applied before this returns,
     * so a status read right after already shows it.
     */
    @Synchronized
    fun start(name: String, steps: List<Step>, loops: Int = 1, seed: Long? = null, again: Boolean = false) {
        job?.cancel()
        val gen = ++generation
        val runs = loops.coerceIn(1, Scenario.MAX_LOOPS)
        val s = seed ?: Impairer.newSeed()
        Impairer.reseed(s)
        skip.set(false)
        _last.value = Run(name, steps, runs, s)
        Report.mark("▶ $name" + (if (runs > 1) " ×$runs" else "") + " · seed $s")
        dev.clumsydroid.usage.Usage.scenario(name, steps, runs, Impairer.fixedSeed.value > 0, again)
        val loopMs = steps.sumOf { it.ms }
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var finished = false
            try {
                for (loop in 0 until runs) for ((i, step) in steps.withIndex()) {
                    synchronized(this@ScenarioRunner) {
                        if (gen != generation) return@launch
                        if (step !is Step.Cut) Impairer.override = Scenarios.configFor(step, Impairer.config)
                    }
                    if (step == Step.Cut) onCut()
                    val next = steps.getOrNull(i + 1) ?: steps.first().takeIf { loop + 1 < runs }
                    val afterMs = steps.drop(i + 1).sumOf { it.ms } + (runs - 1 - loop) * loopMs
                    var left = step.ms
                    var shown: Boolean? = null
                    while (true) {
                        val paused = Impairer.paused
                        if (shown != paused) {
                            // Republished on pause and resume only; while paused the countdown stands still.
                            synchronized(this@ScenarioRunner) {
                                if (gen != generation) return@launch
                                _state.value = State(name, i, steps.size, step.label(), System.currentTimeMillis() + left,
                                    loop, runs, next?.label(), paused, left, afterMs, s)
                            }
                            shown = paused
                        }
                        if (skip.getAndSet(false)) {
                            Report.mark("⏭ skipped the rest of: ${step.label()}")
                            break
                        }
                        if (left <= 0) break
                        val t0 = System.nanoTime()
                        delay(minOf(left, TICK_MS))
                        if (!paused) left -= (System.nanoTime() - t0) / 1_000_000
                    }
                }
                finished = true
            } finally {
                synchronized(this@ScenarioRunner) {
                    if (gen == generation) {
                        Impairer.override = null
                        _state.value = null
                        if (finished) Report.mark("■ $name completed")
                    }
                }
            }
        }
    }

    /** Waits (at most [ms]) until the published state meets [cond], so a reply can show it. */
    fun awaitState(ms: Long = 500, cond: (State?) -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond(_state.value) && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    /** Ends the current step now and goes on with the next one; false when nothing runs. */
    fun next(): Boolean {
        if (_state.value == null) return false
        skip.set(true)
        dev.clumsydroid.usage.Usage.event("next")
        return true
    }

    /** Runs the last scenario again, with the same steps, loops and seed; false if there is none. */
    fun again(): Boolean {
        val r = _last.value ?: return false
        start(r.name, r.steps, r.loops, r.seed, again = true)
        return true
    }

    @Synchronized
    fun cancel() {
        val was = _state.value
        generation++
        job?.cancel()
        job = null
        Impairer.override = null
        _state.value = null
        if (was != null) {
            Report.mark("■ ${was.name} cancelled")
            dev.clumsydroid.usage.Usage.event("scenario_cancel")
        }
    }
}
