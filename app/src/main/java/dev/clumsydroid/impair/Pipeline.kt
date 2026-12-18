package dev.clumsydroid.impair

import android.util.Log
import java.util.PriorityQueue

/**
 * Applies clumsy's functions to the packets of one direction, then hands them to [sink]
 * at the right time, from a single worker thread.
 *
 * Every packet first waits out Lag (as in clumsy, lag runs first), then goes through
 * drop, throttle, duplicate, out-of-order, tamper, TCP RST and bandwidth in that order.
 *
 * One deliberate difference from clumsy: the tunnel terminates TCP itself and never
 * retransmits towards the app. So when an **inbound TCP** packet would be lost (drop,
 * "drop throttled", tamper without checksum), it is delivered later instead, after the
 * delay a real retransmission would take. The app sees the same stall, and the stream stays
 * intact. Outbound packets and UDP are really dropped; the app's own TCP retransmits.
 */
class Pipeline(
    private val dir: Direction,
    name: String,
    /**
     * Driven: no thread of its own. Another thread (the NIO loop) calls [drain] and sleeps for
     * as long as it returns; [attachDriver] says how to wake it. Saves a thread hand-off (a futex
     * wake and sleep) per packet.
     */
    private val driven: Boolean = false,
    private val sink: (ByteArray) -> Unit,
) {
    private class Entry(
        var data: ByteArray,
        var releaseAt: Long,
        var seq: Long,
        var lagged: Boolean,
        /** When the packet entered the pipeline, for the report's delay. */
        val born: Long,
    )

    private val lock = Object()
    private val queue = PriorityQueue(compareBy<Entry>({ it.releaseAt }, { it.seq }))
    private var nextSeq = 0L

    @Volatile
    private var running = true

    private var throttleEnd = 0L
    private var oodHeld: Entry? = null
    private var bandwidthBusyUntil = 0.0
    private var lagLast = 0L
    /** Where Tamper's byte pattern continues (clumsy cycles it across packets). Lock held. */
    private var tamperIx = 0

    // Every random choice, under [lock]; seeded from Impairer.seed so a run can be repeated.
    private var rnd = java.util.Random()
    private var rndEpoch = -1

    /** The random sequence, started over when Impairer is reseeded. Lock held. */
    private fun rng(): java.util.Random {
        val e = Impairer.seedEpoch
        if (e != rndEpoch) {
            rndEpoch = e
            rnd = java.util.Random(Impairer.seed * 31 + dir.ordinal)
        }
        return rnd
    }

    // ---- counts ----
    // Kept here as plain numbers under [lock] (taken for every packet anyway) and added to the
    // shared atomics of Impairer and Report at most every FLUSH_MS, not with ~10 atomic
    // operations per packet.

    private var countPackets = 0L
    private val countHits = LongArray(Fn.entries.size)
    private val countReport = LongArray(Report.N)
    private val countHist = LongArray(Report.HIST)
    private var countDirty = false
    private var lastFlush = 0L

    private fun hit(fn: Fn) {
        countHits[fn.ordinal]++
        countDirty = true
    }

    private fun dropped() {
        countReport[Report.DROPPED]++
        countDirty = true
    }

    private fun countSent(e: Entry, now: Long) {
        val d = (now - e.born).coerceAtLeast(0)
        val c = countReport
        c[Report.SENT]++
        c[Report.SENT_BYTES] += e.data.size.toLong()
        c[Report.DELAY_SUM] += d
        c[Report.DELAY_N]++
        if (d > c[Report.DELAY_MAX]) c[Report.DELAY_MAX] = d
        countHist[Report.bucketOf(d)]++
        countDirty = true
    }

    /** Hands the counts to Impairer and Report when due ([force]: now). Lock held. */
    private fun flushCounts(now: Long, force: Boolean = false) {
        if (!countDirty || (!force && now - lastFlush < FLUSH_MS)) return
        Impairer.addCounts(dir, countPackets, countHits)
        Report.add(dir, countReport, countHist)
        countPackets = 0
        countHits.fill(0)
        countReport.fill(0)
        countHist.fill(0)
        countDirty = false
        lastFlush = now
    }

    // ---- threads ----

    private val worker = if (driven) null else Thread(::loop, "clumsy-$name")

    fun start() {
        worker?.start()
    }

    fun stop() {
        running = false
        synchronized(lock) {
            queue.clear()
            flushCounts(now(), force = true)
            lock.notifyAll()
        }
        worker?.interrupt()
    }

    @Volatile
    private var driver: Thread? = null
    private var wake: () -> Unit = {}
    /** Driven: release time the driver sleeps until (MAX_VALUE: no deadline), -1 awake. Lock held. */
    private var driverSleepsUntil = -1L
    private val ready = ArrayList<ByteArray>()

    /** Driven: the calling thread drives this pipeline from now on; [wake] interrupts its sleep. */
    fun attachDriver(wake: () -> Unit) {
        check(driven) { "not a driven pipeline" }
        this.wake = wake
        driver = Thread.currentThread()
    }

    fun submit(data: ByteArray) {
        if (!running) return
        dev.clumsydroid.usage.Usage.packet(data, dir)
        Hosts.observe(data, dir)
        val cfg = Impairer.effective
        // Outside the filter: straight to the sink, still through the queue so delivery stays serial.
        val bypass = cfg.anyEnabled && !Impairer.inScope(cfg, data, dir)
        val lag = !bypass && cfg.sw(Fn.LAG).appliesTo(dir) && (cfg.lagMs > 0 || cfg.lagJitterMs > 0)
        val wakeDriver: Boolean
        synchronized(lock) {
            val born = now()
            countPackets++
            countReport[Report.OFFERED]++
            countReport[Report.OFFERED_BYTES] += data.size.toLong()
            countDirty = true
            var at = born
            if (lag) {
                hit(Fn.LAG)
                val j = cfg.lagJitterMs
                val delay = if (j > 0) cfg.lagMs + rng().nextInt(2 * j + 1) - j else cfg.lagMs
                // Jitter never reorders: a packet waits for the one before it, like on a real link.
                at = maxOf(at + delay.coerceAtLeast(0), lagLast)
                lagLast = at
            }
            queue.add(Entry(data, at, nextSeq++, lagged = bypass, born = born))
            if (!driven) {
                lock.notifyAll()
                return
            }
            // Wake the driver only if it sleeps past this packet and is not the one submitting.
            wakeDriver = driverSleepsUntil >= 0 && at < driverSleepsUntil && Thread.currentThread() !== driver
            if (wakeDriver) driverSleepsUntil = -1
        }
        if (wakeDriver) wake()
    }

    /**
     * Driven: releases every packet that is due into the sink, from the driver thread. Returns how
     * long the driver may sleep: -1 until woken, 0 not at all, else milliseconds.
     */
    fun drain(): Long {
        val wait: Long
        synchronized(lock) {
            var now = now()
            while (running) {
                val head = queue.peek() ?: break
                if (head.releaseAt > now) break
                queue.poll()
                if (head === oodHeld) oodHeld = null
                if (head.lagged) {
                    countSent(head, now)
                    ready.add(head.data)
                } else {
                    afterLag(head)
                    now = now()
                }
            }
            flushCounts(now)
            val head = queue.peek()
            var w = if (head == null) -1L else (head.releaseAt - now).coerceAtLeast(0)
            // Unflushed counts: come back in time to hand them over.
            if (countDirty && (w < 0 || w > FLUSH_MS)) w = FLUSH_MS
            driverSleepsUntil = if (w < 0) Long.MAX_VALUE else now + w
            wait = w
        }
        for (i in ready.indices) {
            try {
                sink(ready[i])
            } catch (t: Throwable) {
                Log.w("Pipeline", "$dir sink failed: ${t.message}")
            }
        }
        ready.clear()
        return wait
    }

    private fun loop() {
        while (running) {
            var out: Entry? = null
            try {
                synchronized(lock) {
                    while (running && out == null) {
                        val head = queue.peek()
                        val now = now()
                        flushCounts(now)
                        val wait = if (head == null) 0L else head.releaseAt - now
                        when {
                            // nothing queued: sleep, but not past handing over the counts
                            head == null -> lock.wait(if (countDirty) FLUSH_MS else 0L)
                            wait > 0 -> lock.wait(if (countDirty) minOf(wait, FLUSH_MS) else wait)
                            else -> {
                                queue.poll()
                                if (head === oodHeld) oodHeld = null
                                if (head.lagged) {
                                    countSent(head, now)
                                    out = head
                                } else {
                                    afterLag(head)
                                }
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {
                continue
            }
            val e = out ?: continue
            try {
                sink(e.data)
            } catch (t: Throwable) {
                Log.w("Pipeline", "$dir sink failed: ${t.message}")
            }
        }
    }

    /** Runs every function after lag on one packet (lock held). */
    private fun afterLag(e: Entry) {
        val cfg = Impairer.effective
        val now = now()
        val info = PacketInfo.parse(e.data)
        val retransmits = dir == Direction.INBOUND && info?.isTcp == true
        var at = now.toDouble()

        // Drop
        if (cfg.sw(Fn.DROP).appliesTo(dir) && chance(cfg.dropChance)) {
            hit(Fn.DROP)
            if (!retransmits) { dropped(); return }
            at += retransmitDelay(cfg.dropChance)
        }

        // Throttle: a time frame starts by chance; everything inside it is held until it ends.
        if (cfg.sw(Fn.THROTTLE).appliesTo(dir)) {
            if (now >= throttleEnd && chance(cfg.throttleChance)) throttleEnd = now + cfg.throttleFrameMs
            if (now < throttleEnd) {
                hit(Fn.THROTTLE)
                at = maxOf(at, throttleEnd.toDouble())
                if (cfg.throttleDrop) {
                    if (!retransmits) { dropped(); return }
                    at += retransmitDelay(100.0, maxTries = 1)
                }
            }
        }

        // Duplicate: count copies in total, like clumsy.
        val copies = if (cfg.sw(Fn.DUPLICATE).appliesTo(dir) && chance(cfg.dupChance)) {
            hit(Fn.DUPLICATE); cfg.dupCount
        } else 1

        // Copies start from the bytes as they arrived: copy 0 is tampered in place below.
        val pristine = if (copies > 1) e.data.copyOf() else e.data
        repeat(copies) { i ->
            var data = if (i == 0) e.data else pristine.copyOf()
            var pAt = at

            if (info != null && cfg.sw(Fn.TAMPER).appliesTo(dir) && info.payloadLen > 0 && chance(cfg.tamperChance)) {
                hit(Fn.TAMPER)
                val good = if (retransmits && !cfg.tamperChecksum) data.copyOf() else null
                tamperIx = PacketInfo.tamper(data, info, tamperIx)
                if (cfg.tamperChecksum) {
                    PacketInfo.fixTransportChecksum(data, info)
                } else if (dir == Direction.OUTBOUND) {
                    // The tunnel never checks client checksums; a real receiver would discard it.
                    dropped()
                    return@repeat
                } else if (good != null) {
                    // The app's kernel discards the corrupt copy; the intact one follows as a retransmission.
                    schedule(data, pAt, e.born)
                    data = good
                    pAt += retransmitDelay(0.0)
                }
            }

            if (info != null && info.isTcp && cfg.sw(Fn.RESET).appliesTo(dir) &&
                info.totalLen > info.ipHeaderLen + 20 && chance(cfg.resetChance)
            ) {
                hit(Fn.RESET)
                PacketInfo.setRst(data, info)
                PacketInfo.fixTransportChecksum(data, info)
            }

            // Bandwidth: paced through a queue (clumsy drops instead, which inbound TCP cannot survive here).
            val kbps = if (dir == Direction.INBOUND) cfg.bandwidthKBps else cfg.bandwidthUpKBps
            if (cfg.sw(Fn.BANDWIDTH).appliesTo(dir) && kbps > 0) {
                val start = maxOf(pAt, bandwidthBusyUntil)
                if (start > pAt) hit(Fn.BANDWIDTH)
                bandwidthBusyUntil = start + data.size * 1000.0 / (kbps * 1024.0)
                pAt = start
            }

            schedule(data, pAt, e.born)
        }
    }

    /** Queues a final packet; implements out-of-order by holding one packet back. */
    private fun schedule(data: ByteArray, at: Double, born: Long) {
        val cfg = Impairer.effective
        val entry = Entry(data, kotlin.math.ceil(at).toLong(), nextSeq++, lagged = true, born = born)
        queue.add(entry)

        val held = oodHeld
        if (held != null) {
            // Release the held packet right after this one: the two have swapped places.
            queue.remove(held)
            held.releaseAt = entry.releaseAt
            held.seq = nextSeq++
            queue.add(held)
            oodHeld = null
        } else if (cfg.sw(Fn.OOD).appliesTo(dir) && chance(cfg.oodChance)) {
            hit(Fn.OOD)
            queue.remove(entry)
            entry.releaseAt += OOD_GIVE_UP_MS // sent anyway if nothing follows soon
            queue.add(entry)
            oodHeld = entry
        }
    }

    private fun chance(pct: Double): Boolean =
        pct >= 100.0 || (pct > 0.0 && rng().nextDouble() * 100.0 < pct)

    /** Time a TCP sender needs to recover a lost segment: 200 ms RTO doubling per repeated loss. */
    private fun retransmitDelay(lossPct: Double, maxTries: Int = 6): Double {
        var delay = 0.0
        var rto = MIN_RTO_MS
        var tries = 0
        do {
            delay += rto
            rto *= 2
            tries++
        } while (tries < maxTries && chance(lossPct))
        return delay
    }

    private fun now(): Long = System.nanoTime() / 1_000_000

    private companion object {
        const val MIN_RTO_MS = 200.0
        const val OOD_GIVE_UP_MS = 10L
        /** Longest the counts wait before Impairer and Report see them. */
        const val FLUSH_MS = 100L
    }
}
