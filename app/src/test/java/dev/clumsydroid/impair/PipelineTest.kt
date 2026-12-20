package dev.clumsydroid.impair

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.concurrent.CopyOnWriteArrayList

/** Every case runs twice: with the pipeline's own thread, and driven from outside as TunThread's inbound is. */
@RunWith(Parameterized::class)
class PipelineTest(private val driven: Boolean) {

    /** Stands in for the NIO loop: drains, then sleeps as told until woken. */
    private class Driver(val p: Pipeline) : Thread("test-driver") {
        private val mon = Object()
        private var woken = false
        @Volatile private var stop = false
        var wakes = 0

        override fun run() {
            p.attachDriver { synchronized(mon) { woken = true; wakes++; mon.notifyAll() } }
            while (!stop) {
                val w = p.drain()
                synchronized(mon) {
                    if (!woken && w != 0L) mon.wait(if (w < 0) 0 else w)
                    woken = false
                }
            }
        }

        fun halt() {
            stop = true
            synchronized(mon) { woken = true; mon.notifyAll() }
            join(1000)
        }
    }

    private val drivers = mutableListOf<Driver>()

    /** A started pipeline in this run's mode. */
    private fun make(dir: Direction, name: String, sink: (ByteArray) -> Unit): Pipeline =
        Pipeline(dir, name, driven = driven, sink = sink).also {
            it.start()
            if (driven) drivers += Driver(it).apply { start() }
        }

    private class Out(val atMs: Long, val data: ByteArray)

    private val delivered = CopyOnWriteArrayList<Out>()
    private val t0 = System.nanoTime()
    private var pipeline: Pipeline? = null

    private fun elapsed() = (System.nanoTime() - t0) / 1_000_000

    private fun pipeline(dir: Direction, cfg: ClumsyConfig): Pipeline {
        Impairer.config = cfg
        return make(dir, "test") { delivered.add(Out(elapsed(), it)) }.also { pipeline = it }
    }

    @After
    fun tearDown() {
        pipeline?.stop()
        drivers.forEach { it.halt() }
        Impairer.config = ClumsyConfig()
    }

    private fun only(fn: Fn, cfg: ClumsyConfig = ClumsyConfig()) = cfg.with(fn, FnSwitch(enabled = true))

    private fun waitFor(count: Int, timeoutMs: Long = 2000) {
        val end = System.currentTimeMillis() + timeoutMs
        while (delivered.size < count && System.currentTimeMillis() < end) Thread.sleep(5)
    }

    private fun ids() = delivered.map { it.data[PAYLOAD_AT].toInt() }

    @Test
    fun passesThroughUnchangedWhenNothingEnabled() {
        val p = pipeline(Direction.INBOUND, ClumsyConfig())
        val pkts = (1..20).map { tcp(it) }
        pkts.forEach(p::submit)
        waitFor(20)
        assertEquals((1..20).toList(), ids())
        pkts.zip(delivered).forEach { (a, b) -> assertArrayEquals(a, b.data) }
    }

    @Test
    fun lagDelaysAndKeepsOrder() {
        val p = pipeline(Direction.OUTBOUND, only(Fn.LAG).copy(lagMs = 150))
        val sentAt = elapsed()
        (1..10).forEach { p.submit(tcp(it)) }
        waitFor(10)
        assertEquals((1..10).toList(), ids())
        // Both clocks are whole milliseconds truncated from nanoTime: allow 1 ms of rounding.
        val held = delivered.first().atMs - sentAt
        assertTrue("held $held ms", held >= 149)
    }

    @Test
    fun lagOnlyAppliesToSelectedDirection() {
        val cfg = ClumsyConfig().with(Fn.LAG, FnSwitch(enabled = true, inbound = false, outbound = true)).copy(lagMs = 500)
        val p = pipeline(Direction.INBOUND, cfg)
        p.submit(tcp(1))
        waitFor(1)
        assertTrue(delivered.first().atMs < 200)
    }

    @Test
    fun dropRemovesOutboundAndUdp() {
        val p = pipeline(Direction.INBOUND, only(Fn.DROP).copy(dropChance = 100.0))
        p.submit(udp(1))
        val q = make(Direction.OUTBOUND, "out") { delivered.add(Out(elapsed(), it)) }
        q.submit(tcp(2))
        Thread.sleep(300)
        q.stop()
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun duplicateMakesCountCopies() {
        val p = pipeline(Direction.OUTBOUND, only(Fn.DUPLICATE).copy(dupChance = 100.0, dupCount = 3))
        p.submit(tcp(7))
        waitFor(3)
        Thread.sleep(50)
        assertEquals(listOf(7, 7, 7), ids())
    }

    @Test
    fun outOfOrderSwapsWithNextPacket() {
        val p = pipeline(Direction.INBOUND, only(Fn.OOD).copy(oodChance = 100.0))
        // Submit together so the swap partner is already there.
        (1..3).forEach { p.submit(tcp(it)) }
        waitFor(3)
        assertEquals(listOf(2, 1, 3), ids())
    }

    @Test
    fun throttleHoldsThenReleasesTogether() {
        val p = pipeline(Direction.OUTBOUND, only(Fn.THROTTLE).copy(throttleChance = 100.0, throttleFrameMs = 200))
        val sentAt = elapsed()
        p.submit(tcp(1))
        Thread.sleep(50)
        p.submit(tcp(2))
        waitFor(2)
        assertEquals(listOf(1, 2), ids())
        // Both clocks are whole milliseconds truncated from nanoTime: allow 1 ms of rounding.
        assertTrue(delivered.all { it.atMs - sentAt >= 199 })
        assertTrue(delivered[1].atMs - delivered[0].atMs < 30)
    }

    @Test
    fun tamperWithChecksumKeepsPacketValid() {
        val p = pipeline(Direction.INBOUND, only(Fn.TAMPER).copy(tamperChance = 100.0, tamperChecksum = true))
        val original = tcp(1, payloadLen = 40)
        p.submit(original.copyOf())
        waitFor(1)
        val got = delivered.single().data
        assertFalse(original.contentEquals(got))
        assertTrue(checksumValid(got))
        assertArrayEquals(original.copyOf(36), got.copyOf(36)) // headers untouched up to the TCP checksum
    }

    @Test
    fun inboundTcpCorruptWithoutChecksumIsFollowedByRetransmission() {
        val p = pipeline(Direction.INBOUND, only(Fn.TAMPER).copy(tamperChance = 100.0, tamperChecksum = false))
        val original = tcp(1, payloadLen = 40)
        p.submit(original.copyOf())
        waitFor(2)
        assertEquals(2, delivered.size)
        assertFalse(checksumValid(delivered[0].data))
        assertArrayEquals(original, delivered[1].data)
        assertTrue(delivered[1].atMs - delivered[0].atMs >= 195)
    }

    @Test
    fun duplicatesAreTamperedIndependently() {
        val p = pipeline(Direction.INBOUND, only(Fn.TAMPER, only(Fn.DUPLICATE)).copy(dupChance = 100.0, dupCount = 3, tamperChance = 100.0))
        val original = tcp(1, payloadLen = 40)
        p.submit(original.copyOf())
        waitFor(3)
        assertEquals(3, delivered.size)
        for (d in delivered) {
            assertTrue(checksumValid(d.data))
            // Each copy differs from the original in the payload's middle quarter only (10 bytes),
            // not in a copy of an already tampered packet.
            val changed = d.data.indices.filter { it != 36 && it != 37 && d.data[it] != original[it] }
            assertEquals(changed.toString(), 10, changed.size)
        }
    }

    @Test
    fun tamperPatternContinuesPerPipeline() {
        val a = tcp(1, payloadLen = 40)
        val b = a.copyOf()
        val info = PacketInfo.parse(a)!!
        assertEquals(10, PacketInfo.tamper(a, info, 0))
        assertEquals(13, PacketInfo.tamper(b, info, 3))
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun countsReachImpairerWithoutTraffic() {
        Impairer.resetCounters()
        val p = pipeline(Direction.INBOUND, only(Fn.DUPLICATE).copy(dupChance = 100.0, dupCount = 2))
        (1..5).forEach { p.submit(tcp(it)) }
        waitFor(10)
        // Counted locally, handed over within FLUSH_MS even though nothing else arrives.
        val end = System.currentTimeMillis() + 1000
        // Packets and hits are added one after the other, so wait for both.
        while ((Impairer.packets.get(Direction.INBOUND.ordinal) < 5 || Impairer.hits.get(Fn.DUPLICATE.ordinal) < 5) &&
            System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals(5, Impairer.packets.get(Direction.INBOUND.ordinal))
        assertEquals(5, Impairer.hits.get(Fn.DUPLICATE.ordinal))
    }

    @Test
    fun submitFromAnotherThreadWakesASleepingDriver() {
        val p = pipeline(Direction.INBOUND, ClumsyConfig())
        Thread.sleep(150) // driver idle, asleep with no deadline
        val sentAt = elapsed()
        Thread { p.submit(tcp(1)) }.apply { start(); join() }
        waitFor(1)
        assertTrue("delivered after ${delivered.single().atMs - sentAt} ms", delivered.single().atMs - sentAt < 50)
    }

    @Test
    fun resetSetsRstFlag() {
        val p = pipeline(Direction.INBOUND, only(Fn.RESET).copy(resetChance = 100.0))
        p.submit(tcp(1))
        waitFor(1)
        val got = delivered.single().data
        assertTrue(got[20 + 13].toInt() and 0x04 != 0)
        assertTrue(checksumValid(got))
    }

    @Test
    fun bandwidthPacesPackets() {
        // 1 KB/s and ~1 KB of packets: the last one leaves about a second after the first.
        val p = pipeline(Direction.INBOUND, only(Fn.BANDWIDTH).copy(bandwidthKBps = 1))
        (1..4).forEach { p.submit(tcp(it, payloadLen = 216)) } // 256 bytes each
        waitFor(4, timeoutMs = 3000)
        assertEquals((1..4).toList(), ids())
        val spread = delivered.last().atMs - delivered.first().atMs
        assertTrue("spread $spread", spread in 650..900)
    }

    @Test
    fun jitterVariesDelayButKeepsOrder() {
        val p = pipeline(Direction.INBOUND, only(Fn.LAG).copy(lagMs = 200, lagJitterMs = 150))
        val sentAt = elapsed()
        (1..40).forEach { p.submit(tcp(it)); Thread.sleep(3) }
        waitFor(40, timeoutMs = 3000)
        assertEquals((1..40).toList(), ids())
        val first = delivered.first().atMs - sentAt
        assertTrue("first after $first ms", first >= 49) // 1 ms of clock rounding
        assertTrue("last at ${delivered.last().atMs}", delivered.last().atMs < 1000)
        // Gaps vary: with ±150 ms jitter, packets 3 ms apart do not all leave 3 ms apart.
        val gaps = delivered.zipWithNext { a, b -> b.atMs - a.atMs }
        assertTrue("gaps $gaps", gaps.any { it >= 20 })
    }

    @Test
    fun bandwidthHasSeparateUploadLimit() {
        val cfg = only(Fn.BANDWIDTH).copy(bandwidthKBps = 1000, bandwidthUpKBps = 1)
        val p = pipeline(Direction.OUTBOUND, cfg)
        (1..4).forEach { p.submit(tcp(it, payloadLen = 216)) }
        waitFor(4, timeoutMs = 3000)
        val spread = delivered.last().atMs - delivered.first().atMs
        assertTrue("upload spread $spread", spread in 650..900)
    }

    @Test
    fun oldConfigWithOneBandwidthKeepsItForUpload() {
        val old = """{"bandwidthKBps":64}"""
        val c = ClumsyConfig.fromJson(old)
        assertEquals(64, c.bandwidthKBps)
        assertEquals(64, c.bandwidthUpKBps)
        assertEquals(0, c.lagJitterMs)
    }

    @Test
    fun networkProfilesApplyAndMatch() {
        val withFilter = only(Fn.DUPLICATE).copy(filter = "tcp 443", dupCount = 7)
        val g3 = NetProfiles.byKey("3G")!!.apply(withFilter)
        assertEquals(100, g3.lagMs); assertEquals(20, g3.lagJitterMs)
        assertEquals(1.0, g3.dropChance, 0.0)
        assertEquals(94, g3.bandwidthKBps); assertEquals(31, g3.bandwidthUpKBps)
        assertEquals(setOf(Fn.LAG, Fn.DROP, Fn.BANDWIDTH), Fn.entries.filter { g3.sw(it).enabled }.toSet())
        assertEquals("tcp 443", g3.filter)
        assertEquals(7, g3.dupCount)
        assertEquals("3g", NetProfiles.match(g3)?.key)
        assertEquals(null, NetProfiles.match(g3.copy(lagMs = 101)))
        assertEquals("off", NetProfiles.match(ClumsyConfig())?.key)
        val offline = NetProfiles.byKey("offline")!!.apply(ClumsyConfig())
        assertEquals(100.0, offline.dropChance, 0.0)
        assertEquals(setOf(Fn.DROP), Fn.entries.filter { offline.sw(it).enabled }.toSet())
        // Every profile is a fixed point and recognised as itself.
        for (p in NetProfiles.all) assertEquals(p.key, NetProfiles.match(p.apply(ClumsyConfig()))?.key)
    }

    @Test
    fun configRoundTripsThroughJson() {
        val cfg = only(Fn.TAMPER, only(Fn.LAG)).copy(lagMs = 321, lagJitterMs = 40, dropChance = 12.5,
            tamperChecksum = false, bandwidthKBps = 500, bandwidthUpKBps = 60)
        assertEquals(cfg, ClumsyConfig.fromJson(cfg.toJson()))
        assertEquals(ClumsyConfig(), ClumsyConfig.fromJson("not json"))
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "driven={0}")
        fun modes() = listOf(false, true)

        private const val PAYLOAD_AT = 40 // first payload byte carries the packet id

        fun tcp(id: Int, payloadLen: Int = 8): ByteArray = ipv4(6, 20, payloadLen, id).also {
            it[20 + 12] = 0x50 // data offset 5
            it[20 + 13] = 0x18 // PSH|ACK
            PacketInfo.fixTransportChecksum(it, PacketInfo.parse(it)!!)
        }

        fun udp(id: Int): ByteArray = ipv4(17, 8, 8, id, payloadAt = 28)

        private fun ipv4(proto: Int, l4: Int, payloadLen: Int, id: Int, payloadAt: Int = PAYLOAD_AT): ByteArray {
            val total = 20 + l4 + payloadLen
            val b = ByteArray(total)
            b[0] = 0x45
            b[2] = (total shr 8).toByte(); b[3] = total.toByte()
            b[8] = 64
            b[9] = proto.toByte()
            byteArrayOf(10, 0, 0, 1).copyInto(b, 12)
            byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34).copyInto(b, 16)
            for (i in payloadAt until total) b[i] = (i * 7).toByte()
            b[payloadAt] = id.toByte()
            if (proto == 17) { b[24] = 0; b[25] = (8 + payloadLen).toByte() }
            return b
        }

        /** Independent check: one's-complement sum over pseudo-header + segment must be 0xFFFF. */
        fun checksumValid(b: ByteArray): Boolean {
            fun u16(i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            val total = u16(2)
            var sum = 0L
            for (i in 12 until 20 step 2) sum += u16(i)
            sum += b[9].toInt() and 0xFF
            sum += total - 20
            var i = 20
            while (i + 1 < total) { sum += u16(i); i += 2 }
            if (i < total) sum += (b[i].toInt() and 0xFF) shl 8
            while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
            return sum == 0xFFFFL
        }
    }
}
