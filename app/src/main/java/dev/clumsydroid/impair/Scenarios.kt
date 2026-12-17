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

    /** Reset every open connection at once, as when the device changes network. */
    data object Cut : Step {
        override val ms = 0L
    }
}

class Scenario(val key: String, val name: String, val steps: List<Step>, val event: Boolean = false) {
    val summary: String get() = steps.joinToString(" → ") { it.label() }
}

fun Step.label(): String = when (this) {
    Step.Cut -> "cut connections"
    is Step.Network -> {
        val name = NetProfiles.byKey(profile)?.name?.substringBefore(" (")?.substringBefore(" /") ?: profile
        "$name ${secs(ms)}"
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
        parseSteps(sv.steps) { }?.let { Scenario(sv.name, sv.name, it) }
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
                error("step '$raw': use <profile>:<seconds> or cut"); return null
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
    fun configFor(step: Step.Network, base: ClumsyConfig): ClumsyConfig =
        NetProfiles.byKey(step.profile)?.apply(base)
            ?: SavedProfiles.byName(step.profile)?.applyTo(base)
            ?: base
}

/**
 * Scenarios the user saved: a name and steps in the same text form as adb's `steps=`, kept as
 * text so a step naming a saved profile follows that profile. Persisted by Settings.
 */
object SavedScenarios {
    class Saved(val name: String, val steps: String)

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

    fun put(name: String, steps: String): List<Saved> {
        val n = name.trim()
        _list.value = _list.value.filterNot { it.name.equals(n, ignoreCase = true) } + Saved(n, steps)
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
        list.forEach { put(JSONObject().put("name", it.name).put("steps", it.steps)) }
    }

    fun fromJson(a: JSONArray?): List<Saved> = buildList {
        if (a == null) return@buildList
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val steps = o.optString("steps").trim()
            if (badName(name) != null || steps.isEmpty()) continue
            add(Saved(name, steps))
        }
    }.distinctBy { it.name.lowercase() }
}

/** A step in the text form [Scenarios.parseSteps] reads. */
fun Step.text(): String = when (this) {
    is Step.Network -> profile + ":" + if (ms % 1000 == 0L) "${ms / 1000}" else "%.1f".format(java.util.Locale.ROOT, ms / 1000.0)
    Step.Cut -> "cut"
}

/** Runs one scenario at a time. */
object ScenarioRunner {
    class State(
        val name: String,
        val index: Int,
        val total: Int,
        val step: String,
        /** System.currentTimeMillis() when the current step ends. */
        val stepEndsAt: Long,
    )

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    /** Called for a Cut step; the VPN service resets the connections. */
    @Volatile
    var onCut: () -> Unit = {}

    /** Bumped by every start and cancel, so a cancelled run never clears its successor's state. */
    private var generation = 0L

    /**
     * Starts [steps], replacing any running scenario. The first step is applied before this
     * returns, so a status read right after already shows it.
     */
    @Synchronized
    fun start(name: String, steps: List<Step>) {
        job?.cancel()
        val gen = ++generation
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                for ((i, step) in steps.withIndex()) {
                    synchronized(this@ScenarioRunner) {
                        if (gen != generation) return@launch
                        _state.value = State(name, i, steps.size, step.label(), System.currentTimeMillis() + step.ms)
                        if (step is Step.Network) Impairer.override = Scenarios.configFor(step, Impairer.config)
                    }
                    if (step == Step.Cut) onCut()
                    delay(step.ms)
                }
            } finally {
                synchronized(this@ScenarioRunner) {
                    if (gen == generation) {
                        Impairer.override = null
                        _state.value = null
                    }
                }
            }
        }
    }

    @Synchronized
    fun cancel() {
        generation++
        job?.cancel()
        job = null
        Impairer.override = null
        _state.value = null
    }
}
