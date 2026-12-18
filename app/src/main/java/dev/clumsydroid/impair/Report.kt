package dev.clumsydroid.impair

import java.util.concurrent.atomic.AtomicLongArray

/**
 * Statistics of one VPN session (Start to Stop), one sample per second, for the HTML report.
 *
 * The pipelines call [offered], [sent] and [dropped] for every packet; each is one atomic add
 * and returns at once while no session runs. A sampler thread closes a sample every second and
 * notes the phase in force then (paused, a scenario step, a preset or custom settings).
 *
 * "Delay" is the time a packet spent inside Clumsy: what lag, throttle, bandwidth and the
 * retransmit delay of a "lost" inbound TCP packet added. It is not the round trip to the
 * server, which Clumsy cannot see for encrypted traffic.
 */
object Report {
    /** Who and what the session was about; filled in by the VPN service. */
    class Meta(
        /** System.currentTimeMillis() at Start. */
        val startedAt: Long,
        /** (label, package) of each target app; empty means all apps. */
        val targets: List<Pair<String, String>>,
        val device: String,
        val android: String,
        val appVersion: String,
        /** Seed of the random choices at Start; each scenario run takes its own (see the events). */
        val seed: Long = 0,
    )

    /** What was in force during a sample: [label] is short ("4G / LTE", "Paused"), [detail] the values. */
    data class Phase(val label: String, val detail: String)

    class Sample(
        val phase: Int,
        /** Counters, [Direction.ordinal] * [N] + key ([OFFERED] ...). */
        val c: LongArray,
        /** Packets each function acted on during the sample, by [Fn.ordinal]. */
        val hits: LongArray,
    ) {
        fun get(dir: Direction, key: Int) = c[dir.ordinal * N + key]
    }

    class Marker(val atMs: Long, val label: String)

    /** A finished session, ready to render. */
    class Data(
        val meta: Meta,
        /** Seconds per sample: 1, doubled each time a long session is folded to stay small. */
        val stepSec: Int,
        val samples: List<Sample>,
        val phases: List<Phase>,
        /** Offset from Start of each one-off event, such as "Cut all connections". */
        val markers: List<Marker>,
        /** Delay histogram per direction, [HIST] buckets each (see [bucketOf]). */
        val hist: Array<LongArray>,
    )

    const val OFFERED = 0
    const val OFFERED_BYTES = 1
    const val SENT = 2
    const val SENT_BYTES = 3
    const val DROPPED = 4
    const val DELAY_SUM = 5
    const val DELAY_N = 6
    const val DELAY_MAX = 7
    const val N = 8

    const val HIST = 64
    /** Samples kept before pairs are merged: 2 hours at one per second. */
    private const val MAX_SAMPLES = 7200

    /** Log-scale bucket of a delay: four per doubling, so a percentile is within about 19%. */
    fun bucketOf(ms: Long): Int =
        if (ms <= 0) 0 else minOf(HIST - 1, (Math.log(ms + 1.0) / Math.log(2.0) * 4).toInt())

    /** The lowest delay (ms) that falls in [bucket]. */
    fun bucketFloor(bucket: Int): Long = if (bucket == 0) 0 else Math.ceil(Math.pow(2.0, bucket / 4.0) - 1).toLong()

    @Volatile
    private var active = false
    private val cur = AtomicLongArray(2 * N)
    private val hist = AtomicLongArray(2 * HIST)

    private var meta: Meta? = null
    private var startNanos = 0L
    private val samples = ArrayList<Sample>()
    private var stepSec = 1
    private var pending: Sample? = null
    private val phases = ArrayList<Phase>()
    private val markers = ArrayList<Marker>()
    private val lastHits = LongArray(Fn.entries.size)
    private var sampler: Thread? = null

    /** Gives the phase in force now; replaced in tests. */
    @Volatile
    var phaseNow: () -> Phase = ::currentPhase

    fun offered(dir: Direction, bytes: Int) {
        if (!active) return
        val o = dir.ordinal * N
        cur.incrementAndGet(o + OFFERED)
        cur.addAndGet(o + OFFERED_BYTES, bytes.toLong())
    }

    fun sent(dir: Direction, bytes: Int, delayMs: Long) {
        if (!active) return
        val o = dir.ordinal * N
        val d = delayMs.coerceAtLeast(0)
        cur.incrementAndGet(o + SENT)
        cur.addAndGet(o + SENT_BYTES, bytes.toLong())
        cur.addAndGet(o + DELAY_SUM, d)
        cur.incrementAndGet(o + DELAY_N)
        cur.accumulateAndGet(o + DELAY_MAX, d, ::maxOf)
        hist.incrementAndGet(dir.ordinal * HIST + bucketOf(d))
    }

    fun dropped(dir: Direction) {
        if (active) cur.incrementAndGet(dir.ordinal * N + DROPPED)
    }

    /**
     * Adds what a pipeline counted since its last flush, in one go: [c] by the indexes above
     * (DELAY_MAX is a maximum), [h] per delay bucket.
     */
    fun add(dir: Direction, c: LongArray, h: LongArray) {
        if (!active) return
        val o = dir.ordinal * N
        for (i in 0 until N) {
            if (c[i] == 0L) continue
            if (i == DELAY_MAX) cur.accumulateAndGet(o + i, c[i], ::maxOf) else cur.addAndGet(o + i, c[i])
        }
        for (b in 0 until HIST) if (h[b] != 0L) hist.addAndGet(dir.ordinal * HIST + b, h[b])
    }

    /** A one-off event to show on the charts, such as "Cut all connections". */
    @Synchronized
    fun mark(label: String, atMs: Long = (System.nanoTime() - startNanos) / 1_000_000) {
        if (active) markers += Marker(atMs, label)
    }

    /** Starts a session, ending any other (which is discarded). */
    @Synchronized
    fun start(m: Meta, sampleThread: Boolean = true) {
        stopSampler()
        meta = m
        startNanos = System.nanoTime()
        samples.clear(); phases.clear(); markers.clear()
        stepSec = 1
        pending = null
        for (i in 0 until cur.length()) cur.set(i, 0)
        for (i in 0 until hist.length()) hist.set(i, 0)
        for (f in Fn.entries) lastHits[f.ordinal] = Impairer.hits.get(f.ordinal)
        active = true
        if (sampleThread) sampler = Thread(::sampleLoop, "clumsy-report").apply { isDaemon = true; start() }
    }

    /** Ends the session; null when nothing was running or no packet went through. */
    @Synchronized
    fun stop(): Data? {
        if (!active) return null
        stopSampler()
        // The last, partial second counts when it carried traffic.
        if ((0 until 2).any { cur.get(it * N + OFFERED) > 0 }) tick()
        active = false
        val m = meta ?: return null
        pending?.let { samples += it; pending = null }
        if (samples.none { s -> Direction.entries.any { s.get(it, OFFERED) > 0 } }) return null
        return Data(m, stepSec, samples.toList(), phases.toList(), markers.toList(),
            Array(2) { d -> LongArray(HIST) { hist.get(d * HIST + it) } })
    }

    val isActive: Boolean get() = active

    private fun stopSampler() {
        val t = sampler ?: return
        sampler = null
        t.interrupt()
        try { t.join(500) } catch (_: InterruptedException) { }
    }

    private fun sampleLoop() {
        var next = System.nanoTime()
        try {
            while (!Thread.currentThread().isInterrupted) {
                next += 1_000_000_000L
                val wait = (next - System.nanoTime()) / 1_000_000
                if (wait > 0) Thread.sleep(wait)
                synchronized(this) { if (active && sampler === Thread.currentThread()) tick() }
            }
        } catch (_: InterruptedException) {
        }
    }

    /** Closes one second: takes the counters, the function hits and the phase. Lock held. */
    internal fun tick() {
        val c = LongArray(2 * N) { cur.getAndSet(it, 0) }
        val hits = LongArray(Fn.entries.size) { i ->
            val now = Impairer.hits.get(i)
            (now - lastHits[i]).coerceAtLeast(0).also { lastHits[i] = now }
        }
        val p = phaseNow()
        var idx = phases.indexOf(p)
        if (idx < 0) { phases += p; idx = phases.size - 1 }
        add(Sample(idx, c, hits))
    }

    /** Keeps at most [MAX_SAMPLES]: past that, pairs merge and each sample spans twice as long. */
    private fun add(s: Sample) {
        if (stepSec == 1) { samples += s; fold(); return }
        val p = pending
        if (p == null) { pending = s; return }
        pending = null
        samples += merge(p, s)
        fold()
    }

    private fun fold() {
        if (samples.size < MAX_SAMPLES) return
        val merged = samples.chunked(2) { if (it.size == 2) merge(it[0], it[1]) else it[0] }
        samples.clear(); samples += merged
        stepSec *= 2
    }

    /** Sums two samples; the maximum stays a maximum, the phase is the first one's. */
    internal fun merge(a: Sample, b: Sample): Sample {
        val c = LongArray(2 * N) { i -> if (i % N == DELAY_MAX) maxOf(a.c[i], b.c[i]) else a.c[i] + b.c[i] }
        return Sample(a.phase, c, LongArray(a.hits.size) { a.hits[it] + b.hits[it] })
    }

    /** Paused, a scenario step, a preset, a saved profile, custom settings or nothing on; the filter goes with it. */
    fun currentPhase(): Phase {
        val cfg = Impairer.config
        val filter = if (cfg.filter.isEmpty()) "" else " · filter: ${cfg.filter}"
        val run = ScenarioRunner.state.value
        return when {
            Impairer.paused -> Phase("Paused", "Traffic passed untouched")
            run != null -> Phase(run.name + (if (run.loops > 1) " ${run.loop + 1}/${run.loops}" else "") + ": ${run.step}",
                (Impairer.override ?: cfg).describe() + filter)
            !cfg.anyEnabled -> Phase("Off", "No function on$filter")
            else -> Phase(NetProfiles.match(cfg)?.name ?: SavedProfiles.match(cfg)?.name ?: "Custom", cfg.describe() + filter)
        }
    }
}
