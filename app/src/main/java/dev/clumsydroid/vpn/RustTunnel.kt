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

    private val engine = Engine((Impairer.override ?: Impairer.config).toRust())
    private val bridge = Thread(::bridgeLoop, "clumsy-bridge").apply { isDaemon = true }

    @Volatile
    private var running = false

    private var sentConfig: ClumsyConfig? = null
    private var sentPaused = false
    private var sentEpoch = 0
    private var lastHosts: List<String> = emptyList()

    /** The file the engine records to, and how many recordings it had ended on its own. */
    @Volatile
    private var recording: File? = null
    private var captureEnded = 0uL

    private val protector = object : SocketProtector {
        override fun protect(fd: Int): Boolean = vpn.protect(fd)
    }

    /** Hands the TUN over to the engine (it closes it on [stop]) and starts. */
    fun start(tun: ParcelFileDescriptor) {
        sentConfig = Impairer.override ?: Impairer.config
        sentPaused = Impairer.paused
        sentEpoch = Impairer.seedEpoch
        engine.setPaused(sentPaused)
        engine.setIpv6Upstream(ipv6Upstream)
        // REC pressed before Start, or kept over a restart: carry on in the same file.
        Capture.state.value?.let { startRecording(it.file) }
        Capture.recorder = this
        engine.start(tun.detachFd(), protector, Impairer.seed)
        running = true
        bridge.start()
    }

    /** Resets every open connection, as when the device changes network. */
    fun cutAll() = engine.cutAll()

    /** Whether the network under the tunnel has IPv6; see ClumsyVpnService. */
    @Volatile
    var ipv6Upstream: Boolean = false
        set(v) {
            field = v
            engine.setIpv6Upstream(v)
        }

    /** Stops the engine (which closes the TUN) and frees it. */
    fun shutdown() {
        running = false
        bridge.interrupt()
        try { bridge.join(500) } catch (_: InterruptedException) { }
        if (Capture.recorder === this) Capture.recorder = null
        engine.stop()
        takeCounts()
        engine.close()
    }

    // ---- Capture.Recorder ----

    override fun startRecording(file: File) {
        recording = file
        engine.captureStart(file.absolutePath)
    }

    override fun stopRecording() {
        recording = null
        engine.captureStop()
    }

    // ---- the bridge ----

    private fun bridgeLoop() {
        var lastCounts = 0L
        try {
            while (running) {
                sendControl()
                val now = System.nanoTime() / 1_000_000
                if (now - lastCounts >= COUNTS_MS) {
                    lastCounts = now
                    takeCounts()
                    takeSnapshot()
                }
                Thread.sleep(CONTROL_MS)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.e(TAG, "bridge failed", e)
        }
    }

    private fun sendControl() {
        // A running scenario replaces the functions for its current step, as Impairer.effective.
        val cfg = Impairer.override ?: Impairer.config
        if (cfg != sentConfig) {
            sentConfig = cfg
            engine.update(cfg.toRust())
        }
        val paused = Impairer.paused
        if (paused != sentPaused) {
            sentPaused = paused
            engine.setPaused(paused)
        }
        val epoch = Impairer.seedEpoch
        if (epoch != sentEpoch) {
            sentEpoch = epoch
            engine.reseed(Impairer.seed)
        }
    }

    @Synchronized
    private fun takeCounts() {
        val c: Counts = engine.takeCounts()
        Impairer.addCounts(Direction.INBOUND, c.inbound.offered.toLong(), LongArray(0))
        Impairer.addCounts(Direction.OUTBOUND, c.outbound.offered.toLong(), LongArray(c.hits.size) { c.hits[it].toLong() })
        Report.add(Direction.INBOUND, c.inbound.forReport(), LongArray(Report.HIST) { c.inbound.hist.getOrElse(it) { 0uL }.toLong() })
        Report.add(Direction.OUTBOUND, c.outbound.forReport(), LongArray(Report.HIST) { c.outbound.hist.getOrElse(it) { 0uL }.toLong() })
    }

    private fun takeSnapshot() {
        val s = engine.snapshot()
        if (s.recentHosts != lastHosts) {
            lastHosts = s.recentHosts
            Hosts.setRecent(s.recentHosts)
        }
        val file = recording ?: return
        if (s.captureEnded != captureEnded) {
            // Full (100 MB) or the disk failed: the engine closed the file.
            captureEnded = s.captureEnded
            if (s.capturePath == null) {
                recording = null
                Capture.ended(file)
                return
            }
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
