package dev.clumsydroid.impair

import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Writes what the Kotlin code answers for thousands of generated inputs, so the Rust port in
 * rust/clumsy-core can be checked against it (tests/corpus.rs). Runs only when asked:
 *
 *   CORPUS_OUT=rust/clumsy-core/tests/corpus ./gradlew :app:testDebugUnitTest --tests '*RustCorpusTest'
 *
 * Inputs come from a fixed seed, so the files only change when the Kotlin behaviour does.
 */
class RustCorpusTest {

    private val out = System.getenv("CORPUS_OUT")?.let { File(it) }

    @After
    fun tearDown() = Hosts.clear()

    @Test
    fun writeCorpus() {
        assumeTrue("set CORPUS_OUT to write the corpus", out != null)
        out!!.mkdirs()
        File(out, "filter.json").writeText(filters())
        File(out, "packets.json").writeText(packets())
        File(out, "random.json").writeText(randoms())
        File(out, "sni.json").writeText(snis())
    }

    // ---- tiny JSON writer: no dependency, every non-ASCII char escaped ----

    private fun str(s: String?): String = if (s == null) "null" else buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' || c > '~' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    private fun hex(b: ByteArray) = str(b.joinToString("") { "%02x".format(it) })

    // ---- filter ----

    private val words = listOf(
        "tcp", "udp", "icmp", "port", "ip", "host", "not", "and", "or", "!", "&&", "||", "(", ")",
        "443", "80", "53", "7777", "7000-7100", "65535", "70000", "-1", "+5", "1-", "5-3", "0-0",
        "10.0.0.0/8", "192.168.1.5", "203.0.113.7", "203.0.113.0/24", "0.0.0.0/0", "1.2.3.4/33",
        "+1.2.3.4", "300.1.1.1", "1.2.3", "01.2.3.4", "::1", "::", ":::", "2001:db8::/32", "fe80::1",
        "::ffff:1.2.3.4", "1:2:3:4:5:6:7:8", "1:2:3:4:5:6:7:8:9", "1::2::3", "ff/129", "-1::",
        "example.com", "*.example.com", "api.example.com", "cdn.net", "example.com.", "bad_host-",
        "a..b", "-a.com", "x", "banana", "TCP", "Host", "\u0664\u0664\u0663", "\uff11\uff12",
        "\u00a0", "\u2003", "\u0085", "\u001c", "caf\u00e9.com", "İ", "ß",
    )
    private val seps = listOf(" ", " ", " ", "", "  ", "\t", "\n")

    private fun ipBytes(s: String) = Filter.ipv4(s) ?: Filter.ipv6(s)!!

    private val remotes: List<Filter.Packet> = run {
        val r = java.util.Random(7)
        val ips = listOf("203.0.113.7", "93.184.216.34", "10.1.2.3", "192.168.1.5", "8.8.8.8",
            "198.51.100.9", "::1", "2001:db8::5", "fe80::1", "172.16.0.1")
        val protos = listOf(1, 6, 17, 58, 2)
        val ports = listOf(-1, 53, 80, 443, 7777, 7050, 65535, 0)
        List(60) { Filter.Packet(protos[r.nextInt(protos.size)], ipBytes(ips[r.nextInt(ips.size)]), ports[r.nextInt(ports.size)]) }
    }

    private fun filters(): String {
        // Hosts the filters can match on: one DNS answer, one SNI.
        val dns = FilterTest.dnsResponse("api.example.com", cname = "edge.cdn.net", a = byteArrayOf(198.toByte(), 51, 100, 9))
        Hosts.dnsAnswers(dns, 0, dns.size)
        Hosts.learn(ipBytes("93.184.216.34"), listOf("www.Example.com."))

        val r = java.util.Random(1)
        val texts = mutableListOf("", "   ", "udp port 7777", "tcp 443", "host *.example.com",
            "  UDP  port 7777 and ( tcp or icmp ) ")
        texts += FilterPresets.all.map { it.filter }
        repeat(4000) {
            val n = 1 + r.nextInt(7)
            texts += buildString {
                repeat(n) { i -> if (i > 0) append(seps[r.nextInt(seps.size)]); append(words[r.nextInt(words.size)]) }
            }
        }
        val sb = StringBuilder("{\n\"hosts\": {\"dns\": ${hex(dns)}, \"learn\": [[${hex(ipBytes("93.184.216.34"))}, \"www.Example.com.\"]]},\n")
        sb.append("\"remotes\": [")
        remotes.forEachIndexed { i, p -> if (i > 0) sb.append(','); sb.append("[${p.protocol},${hex(p.ip)},${p.port}]") }
        sb.append("],\n\"cases\": [\n")
        texts.forEachIndexed { i, t ->
            if (i > 0) sb.append(",\n")
            val check = Filter.check(t)
            val parsed = try { Filter.parse(t) } catch (e: Filter.Error) { null }
            val matches = parsed?.let { f -> remotes.joinToString("") { if (f.matches(it)) "1" else "0" } }
            sb.append("{\"text\":${str(t)},\"check\":${str(check)},\"normalize\":${str(Filter.normalize(t))},\"matches\":${str(matches)}}")
        }
        return sb.append("\n]}\n").toString()
    }

    // ---- packets: parse, remote end, checksum ----

    private fun packets(): String {
        val r = java.util.Random(2)
        val sb = StringBuilder("[\n")
        repeat(3000) { n ->
            val b = randomPacket(r)
            val info = PacketInfo.parse(b)
            if (n > 0) sb.append(",\n")
            sb.append("{\"b\":${hex(b)}")
            if (info != null) {
                sb.append(",\"info\":[${info.ipHeaderLen},${info.totalLen},${info.protocol},${info.payloadOffset},${info.isV6}]")
                for ((key, dir) in listOf("out" to Direction.OUTBOUND, "in" to Direction.INBOUND)) {
                    val rem = Filter.remoteOf(b, dir)!!
                    sb.append(",\"$key\":[${rem.protocol},${hex(rem.ip)},${rem.port}]")
                }
                if (info.isTcp || info.isUdp) {
                    val c = b.copyOf()
                    PacketInfo.fixTransportChecksum(c, info)
                    sb.append(",\"csum\":${hex(c)}")
                }
            }
            sb.append("}")
        }
        return sb.append("\n]\n").toString()
    }

    private fun randomPacket(r: java.util.Random): ByteArray {
        val v6 = r.nextBoolean()
        val proto = listOf(6, 17, 1, 58, 0, 43)[r.nextInt(6)]
        val hdr = if (v6) 40 else 20
        val l4 = when (proto) { 6 -> 20 + 4 * r.nextInt(4); 17 -> 8; else -> 8 }
        val payload = r.nextInt(80)
        val b = ByteArray(hdr + l4 + payload).also { r.nextBytes(it) }
        if (v6) {
            b[0] = 0x60
            val plen = l4 + payload + (r.nextInt(5) - 2)
            b[4] = (plen shr 8).toByte(); b[5] = plen.toByte()
            b[6] = proto.toByte()
            if (proto == 0 || proto == 43) { b[40] = listOf(6, 17, 0)[r.nextInt(3)].toByte(); b[41] = r.nextInt(3).toByte() }
        } else {
            b[0] = (0x45 + if (r.nextInt(10) == 0) r.nextInt(4) else 0).toByte()
            val total = b.size + (r.nextInt(5) - 2)
            b[2] = (total shr 8).toByte(); b[3] = total.toByte()
            b[9] = proto.toByte()
        }
        if (proto == 6) b[hdr + 12] = ((l4 / 4) shl 4).toByte()
        return when (r.nextInt(8)) {
            0 -> b.copyOf(r.nextInt(b.size + 1))                  // truncated
            1 -> b.also { it[0] = (r.nextInt(256)).toByte() }       // any version nibble
            else -> b
        }
    }

    // ---- java.util.Random, which the Rust pipeline reimplements ----

    private fun randoms(): String {
        val seeds = listOf(0L, 1L, 42L, -7L, 1234567L * 31 + 1, Long.MAX_VALUE, Long.MIN_VALUE)
        val bounds = listOf(1, 2, 3, 7, 10, 16, 100, 301, 1 shl 30, Int.MAX_VALUE, 1_500_000_001)
        val sb = StringBuilder("[\n")
        seeds.forEachIndexed { i, s ->
            val r = java.util.Random(s)
            if (i > 0) sb.append(",\n")
            sb.append("{\"seed\":\"$s\",\"ops\":[")
            for (k in 0 until 200) {
                if (k > 0) sb.append(',')
                if (k % 3 == 2) sb.append("[0,\"${java.lang.Double.doubleToRawLongBits(r.nextDouble())}\"]")
                else { val bd = bounds[k % bounds.size]; sb.append("[$bd,${r.nextInt(bd)}]") }
            }
            sb.append("]}")
        }
        return sb.append("\n]\n").toString()
    }

    // ---- SNI on mutated ClientHellos ----

    private fun snis(): String {
        val r = java.util.Random(3)
        val names = listOf("game.example.org", "API.Example.COM", "x.y", "caf\u00e9.com", "a")
        val sb = StringBuilder("[\n")
        repeat(2000) { n ->
            // clientHello writes UTF-8: "café" puts two bytes above 0x7F on the wire
            var b = FilterTest.clientHello(names[r.nextInt(names.size)])
            when (r.nextInt(4)) {
                0 -> b = b.copyOf(r.nextInt(b.size + 1))
                1 -> repeat(1 + r.nextInt(3)) { b[r.nextInt(b.size)] = r.nextInt(256).toByte() }
                else -> {}
            }
            val got = try { Hosts.sni(b, 0, b.size) } catch (_: IndexOutOfBoundsException) { "!oob" }
            if (n > 0) sb.append(",\n")
            sb.append("[${hex(b)},${str(got)}]")
        }
        return sb.append("\n]\n").toString()
    }
}
