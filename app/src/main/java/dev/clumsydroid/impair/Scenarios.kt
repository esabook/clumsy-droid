package dev.clumsydroid.impair

import kotlinx.coroutines.CoroutineScope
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

    @Synchronized
    fun start(name: String, steps: List<Step>) {
        job?.cancel()
        job = scope.launch {
            try {
                for ((i, step) in steps.withIndex()) {
                    _state.value = State(name, i, steps.size, step.label(), System.currentTimeMillis() + step.ms)
                    when (step) {
                        Step.Cut -> onCut()
                        is Step.Network -> {
                            Impairer.override = Scenarios.configFor(step, Impairer.config)
                            delay(step.ms)
                        }
                    }
                }
            } finally {
                Impairer.override = null
                _state.value = null
            }
        }
    }

    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
        Impairer.override = null
        _state.value = null
    }
}
