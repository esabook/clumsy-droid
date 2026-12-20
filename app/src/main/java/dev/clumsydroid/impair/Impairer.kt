package dev.clumsydroid.impair

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicLongArray

/** Live settings and counters shared by the UI, the adb control interface and the engine (RustTunnel). */
object Impairer {
    private val _config = MutableStateFlow(ClumsyConfig())
    val configFlow: StateFlow<ClumsyConfig> = _config

    /** Handed to the engine by RustTunnel within 50 ms of a change. */
    var config: ClumsyConfig
        get() = _config.value
        set(value) { _config.value = value }

    private val _paused = MutableStateFlow(false)
    /** Paused: the tunnel stays up and connections survive, but every function is bypassed. */
    val pausedFlow: StateFlow<Boolean> = _paused
    var paused: Boolean
        get() = _paused.value
        set(value) { _paused.value = value }

    private val allOff = Fn.entries.fold(ClumsyConfig()) { c, f -> c.with(f, c.sw(f).copy(enabled = false)) }

    /** Set by a running scenario (ScenarioRunner): replaces the functions for its current step. */
    @Volatile
    var override: ClumsyConfig? = null

    /**
     * What applies: nothing while paused, else a scenario step, else the config. RustTunnel
     * hands the engine the same three things separately (pause is its own switch there).
     */
    val effective: ClumsyConfig
        get() = if (_paused.value) allOff else override ?: _config.value

    private val _fixedSeed = MutableStateFlow(0L)
    /** The seed every run uses, or 0 for a new one each time. Persisted by Settings. */
    val fixedSeed: StateFlow<Long> = _fixedSeed
    fun setFixedSeed(seed: Long) { _fixedSeed.value = seed.coerceAtLeast(0) }

    /** Seed of the random choices (drop, jitter, ...) now in use; see [reseed]. */
    @Volatile
    var seed: Long = 0
        private set

    /** Bumped by [reseed]; the engine starts its random sequences over when it changes. */
    @Volatile
    var seedEpoch: Int = 0
        private set

    /**
     * The fixed seed, or a new one of seven digits. SecureRandom: ThreadLocalRandom starts from the
     * same state in every app process (all are forked from the zygote), so its first draw repeats.
     */
    fun newSeed(): Long = _fixedSeed.value.takeIf { it > 0 }
        ?: (1_000_000 + seeds.nextInt(9_000_000)).toLong()

    private val seeds by lazy { java.security.SecureRandom() }

    /** Starts the pipelines' random sequences over from [s]: the same seed gives the same decisions. */
    @Synchronized
    fun reseed(s: Long) {
        seed = s
        seedEpoch++
    }

    /** How many packets each function has acted on since Start. */
    val hits = AtomicLongArray(Fn.entries.size)
    val packets = AtomicLongArray(Direction.entries.size)

    fun hit(fn: Fn) = hits.incrementAndGet(fn.ordinal)

    /** Adds what a pipeline counted since its last flush ([hitCounts] by Fn ordinal). */
    fun addCounts(dir: Direction, packetCount: Long, hitCounts: LongArray) {
        if (packetCount != 0L) packets.addAndGet(dir.ordinal, packetCount)
        for (i in hitCounts.indices) if (hitCounts[i] != 0L) hits.addAndGet(i, hitCounts[i])
    }

    fun resetCounters() {
        for (i in 0 until hits.length()) hits.set(i, 0)
        for (i in 0 until packets.length()) packets.set(i, 0)
    }
}
