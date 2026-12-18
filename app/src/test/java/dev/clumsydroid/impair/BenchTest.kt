package dev.clumsydroid.impair

import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Same workload as rust/clumsy-core/examples/bench.rs. Runs only with BENCH=1:
 *   BENCH=1 ./gradlew :app:testDebugUnitTest --tests '*BenchTest' -i | grep round
 * Host JVM (HotSpot), not ART: it compares the code, not a phone. See PacketBench for ART.
 */
class BenchTest {
    @After
    fun tearDown() = Hosts.clear()

    @Test
    fun bench() {
        assumeTrue(System.getenv("BENCH") == "1")
        PacketBench.run().forEach(::println)
    }
}

/**
 * The workload, without JUnit, so the same code also runs on a phone's ART:
 *   d8 the classes, then `adb shell dalvikvm -cp bench.dex dev.clumsydroid.impair.PacketBench`
 */
object PacketBench {
    @JvmStatic
    fun main(args: Array<String>) {
        run(rounds = args.firstOrNull()?.toInt() ?: 5).forEach(::println)
    }

    private fun packet(i: Int, len: Int): ByteArray {
        val b = ByteArray(len)
        b[0] = 0x45
        b[2] = (len shr 8).toByte(); b[3] = len.toByte()
        b[9] = if (i % 3 == 0) 17 else 6
        byteArrayOf(10, 0, 0, 1).copyInto(b, 12)
        byteArrayOf(93, 184.toByte(), (i % 7).toByte(), 34).copyInto(b, 16)
        val port = intArrayOf(443, 53, 80, 7777)[i % 4]
        b[22] = (port shr 8).toByte(); b[23] = port.toByte()
        b[32] = 0x50
        for (k in 40 until len) b[k] = (k * 7 + i).toByte()
        return b
    }

    fun run(rounds: Int = 3): List<String> {
        val filter = Filter.parse("tcp 443 and not host cdn.example.com or udp and not port 53")
        Hosts.learn(byteArrayOf(93, 184.toByte(), 3, 34), listOf("cdn.example.com"))
        val small = List(64) { packet(it, 80) }
        val big = List(64) { packet(it, 1400) }
        val n = 5_000_000
        return List(rounds) { round ->
            var t = System.nanoTime()
            var hits = 0
            for (i in 0 until n) {
                val r = Filter.remoteOf(small[i and 63], Direction.OUTBOUND) ?: continue
                if (filter.matches(r)) hits++
            }
            val matchNs = (System.nanoTime() - t).toDouble() / n
            val m = n / 10
            t = System.nanoTime()
            for (i in 0 until m) {
                val b = big[i and 63]
                PacketInfo.fixTransportChecksum(b, PacketInfo.parse(b)!!)
            }
            val csumNs = (System.nanoTime() - t).toDouble() / m
            "round $round: filter %.1f ns/packet, checksum 1400 B %.0f ns/packet (hits $hits)".format(matchNs, csumNs)
        }
    }
}
