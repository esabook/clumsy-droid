package dev.clumsydroid.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Fn
import dev.clumsydroid.impair.Hosts
import dev.clumsydroid.impair.Impairer
import dev.clumsydroid.impair.Report
import dev.clumsydroid.usage.Usage
import uniffi.clumsy_core.Counts
import uniffi.clumsy_core.DirCounts
import uniffi.clumsy_core.Engine
import uniffi.clumsy_core.SocketProtector
import java.io.File
import uniffi.clumsy_core.Config as RustConfig
import uniffi.clumsy_core.FnSwitch as RustSwitch

/**
 * The tunnel, run by the Rust engine (rust/clumsy-core): one native thread owns the TUN fd,
 * applies the functions in both directions and carries TCP, UDP and ping over its own sockets.
 *
 * This class never sees a packet. A bridge thread hands the engine what changed (settings,
 * pause, seed, a scenario step) every [CONTROL_MS], and every [COUNTS_MS] brings back the
 * counts for [Impairer] and [Report], the host names for the filter page and the progress of
 * a recording.
 */
class RustTunnel(private val vpn: VpnService) : Capture.Recorder {
    companion object {
        private const val TAG = "RustTunnel"
        const val MTU = 1500
        private const val CONTROL_MS = 50L
        private const val COUNTS_MS = 200L
    }

    /** The settings the engine has: given at construction, then by [sendControl]. */
    private var sentConfig: ClumsyConfig = Impairer.override ?: Impairer.config
    private val engine = Engine(sentConfig.toRust())
    private val bridge = Thread(::bridgeLoop, "clumsy-bridge").apply { isDaemon = true }

    @Volatile
    private var running = false

    /**
     * Set under [lock] before the engine is freed: after that, any call into it would throw.
     * Calls from other threads (cut all from a scenario, the network callback, Capture) can
     * race with [shutdown], so every call takes the lock and checks.
     */
    private var closed = false
    private val lock = Any()

    private inline fun <T> withEngine(block: (Engine) -> T): T? = synchronized(lock) {
        if (closed) null else block(engine)
    }

    private var sentPaused = false
    private var sentEpoch = 0
    private var lastHosts: List<String> = emptyList()

    /** The file the engine records to. */
    @Volatile
    private var recording: File? = null

    private val protector = object : SocketProtector {
        override fun protect(fd: Int): Boolean = vpn.protect(fd)
    }

    /** Hands the TUN over to the engine (it closes it on [stop]) and starts. */
    fun start(tun: ParcelFileDescriptor) {
        sentPaused = Impairer.paused
        sentEpoch = Impairer.seedEpoch
        engine.setPaused(sentPaused)
        engine.setIpv6Upstream(ipv6Upstream)
        // REC pressed before Start, or kept over a restart: carry on in the same file.
        Capture.state.value?.let { startRecording(it.file) }
        try {
            engine.start(tun.detachFd(), protector, Impairer.seed)
        } catch (e: Throwable) {
            synchronized(lock) { closed = true }
            engine.close()
            throw e
        }
        Capture.recorder = this
        running = true
        bridge.start()
    }

    /** Resets every open connection, as when the device changes network. */
    fun cutAll() {
        withEngine { it.cutAll() }
    }

    /** Whether the network under the tunnel has IPv6; see ClumsyVpnService. */
    @Volatile
    var ipv6Upstream: Boolean = false
        set(v) {
            field = v
            withEngine { it.setIpv6Upstream(v) }
        }

    /**
     * Stops the engine (which closes the TUN and the recording's file), brings in its last
     * counts, so call it before Report.stop(), and frees it.
     */
    fun shutdown() {
        running = false
        bridge.interrupt()
        try { bridge.join(500) } catch (_: InterruptedException) { }
        if (Capture.recorder === this) Capture.recorder = null
        synchronized(lock) {
            if (closed) return
            engine.stop()
            takeCounts()
            closed = true
        }
        engine.close()
    }

    // ---- Capture.Recorder ----

    override fun startRecording(file: File) {
        recording = file
        withEngine { it.captureStart(file.absolutePath) }
    }

    override fun stopRecording() {
        recording = null
        withEngine { it.captureStop() }
    }

    // ---- the bridge ----

    private fun bridgeLoop() {
        var lastCounts = 0L
        var failures = 0
        while (running) {
            try {
                withEngine { sendControl(it) }
                val now = System.nanoTime() / 1_000_000
                if (now - lastCounts >= COUNTS_MS) {
                    lastCounts = now
                    withEngine { takeCounts() }
                    takeSnapshot()
                }
                Thread.sleep(CONTROL_MS)
            } catch (_: InterruptedException) {
                return
            } catch (e: Exception) {
                // One bad turn must not leave the engine on stale settings for the rest of
                // the session: log (the first few) and go on.
                if (failures++ < 5) Log.e(TAG, "bridge turn failed", e)
                try { Thread.sleep(CONTROL_MS) } catch (_: InterruptedException) { return }
            }
        }
    }

    private fun sendControl(engine: Engine) {
        // A running scenario replaces the functions for its current step, as Impairer.effective.
        val cfg = Impairer.override ?: Impairer.config
        if (cfg != sentConfig) {
            engine.update(cfg.toRust())
            sentConfig = cfg
        }
        val paused = Impairer.paused
        if (paused != sentPaused) {
            engine.setPaused(paused)
            sentPaused = paused
        }
        val epoch = Impairer.seedEpoch
        if (epoch != sentEpoch) {
            engine.reseed(Impairer.seed)
            sentEpoch = epoch
        }
    }

    /** Under [lock]. */
    private fun takeCounts() {
        val c: Counts = engine.takeCounts()
        Usage.traffic(LongArray(c.traffic.size) { c.traffic[it].toLong() })
        Impairer.addCounts(Direction.INBOUND, c.inbound.offered.toLong(), LongArray(0))
        Impairer.addCounts(Direction.OUTBOUND, c.outbound.offered.toLong(), LongArray(c.hits.size) { c.hits[it].toLong() })
        Report.add(Direction.INBOUND, c.inbound.forReport(), LongArray(Report.HIST) { c.inbound.hist.getOrElse(it) { 0uL }.toLong() })
        Report.add(Direction.OUTBOUND, c.outbound.forReport(), LongArray(Report.HIST) { c.outbound.hist.getOrElse(it) { 0uL }.toLong() })
    }

    private fun takeSnapshot() {
        val s = withEngine { it.snapshot() } ?: return
        if (s.recentHosts != lastHosts) {
            lastHosts = s.recentHosts
            Hosts.setRecent(s.recentHosts)
        }
        val file = recording ?: return
        if (s.captureEnded == file.absolutePath && s.capturePath != file.absolutePath) {
            // Full (100 MB) or the disk failed: the engine closed the file.
            recording = null
            Capture.ended(file)
            return
        }
        if (s.capturePath == file.absolutePath) {
            Capture.progress(file, s.capturePackets.toLong(), s.captureBytes.toLong())
        }
    }
}

/** Report.add's counters, by its indexes (OFFERED ... DELAY_MAX). */
private fun DirCounts.forReport(): LongArray {
    val c = LongArray(Report.N)
    c[Report.OFFERED] = offered.toLong()
    c[Report.OFFERED_BYTES] = offeredBytes.toLong()
    c[Report.SENT] = sent.toLong()
    c[Report.SENT_BYTES] = sentBytes.toLong()
    c[Report.DROPPED] = dropped.toLong()
    c[Report.DELAY_SUM] = delayMsSum.toLong()
    c[Report.DELAY_N] = sent.toLong()
    c[Report.DELAY_MAX] = delayMsMax.toLong()
    return c
}

/** The engine's copy of the settings; it checks the ranges again itself. */
internal fun ClumsyConfig.toRust() = RustConfig(
    switches = Fn.entries.map { sw(it).let { s -> RustSwitch(s.enabled, s.inbound, s.outbound) } },
    lagMs = lagMs,
    lagJitterMs = lagJitterMs,
    dropChance = dropChance,
    throttleFrameMs = throttleFrameMs,
    throttleChance = throttleChance,
    throttleDrop = throttleDrop,
    dupCount = dupCount,
    dupChance = dupChance,
    oodChance = oodChance,
    tamperChance = tamperChance,
    tamperChecksum = tamperChecksum,
    resetChance = resetChance,
    bandwidthKbps = bandwidthKBps,
    bandwidthUpKbps = bandwidthUpKBps,
    filter = filter,
    ipv4Only = ipv4Only,
)
