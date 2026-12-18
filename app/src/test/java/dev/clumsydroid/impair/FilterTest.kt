package dev.clumsydroid.impair

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class FilterTest {

    private fun ip(s: String) = Filter.ipv4(s) ?: Filter.ipv6(s)!!
    private fun pkt(proto: Int, ip: String, port: Int = -1) = Filter.Packet(proto, ip(ip), port)
    private fun m(expr: String, p: Filter.Packet) = Filter.parse(expr).matches(p)

    private val udp7777 = pkt(17, "203.0.113.7", 7777)
    private val tcp443 = pkt(6, "93.184.216.34", 443)
    private val icmp = pkt(1, "8.8.8.8")

    @After
    fun tearDown() {
        Hosts.clear()
        Impairer.config = ClumsyConfig()
    }

    @Test
    fun protocolAndPort() {
        assertTrue(m("udp port 7777", udp7777))
        assertFalse(m("udp port 7777", tcp443))
        assertTrue(m("tcp 443", tcp443))
        assertFalse(m("tcp 443", pkt(6, "1.1.1.1", 80)))
        assertTrue(m("udp 7000-8000", udp7777))
        assertTrue(m("7777", udp7777))
        assertTrue(m("icmp", icmp))
        assertFalse(m("port 443", icmp))
    }

    @Test
    fun addressesAndCidr() {
        assertTrue(m("ip 203.0.113.7", udp7777))
        assertTrue(m("203.0.113.0/24", udp7777))
        assertFalse(m("ip 203.0.114.0/24", udp7777))
        assertTrue(m("ip 0.0.0.0/0", tcp443))
    }

    @Test
    fun booleanLogicAndPrecedence() {
        assertTrue(m("tcp or udp", udp7777))
        assertFalse(m("not udp", udp7777))
        assertTrue(m("!udp", tcp443))
        assertTrue(m("udp && port 7777 || tcp", tcp443))
        // and binds tighter than or: icmp or (udp and port 1)
        assertTrue(m("icmp or udp and port 1", icmp))
        assertFalse(m("(icmp or udp) and port 1", icmp))
        assertTrue(m("not (tcp 443)", udp7777))
    }

    @Test
    fun badExpressionsExplainWhy() {
        assertNotNull(Filter.check("udp port"))
        assertNotNull(Filter.check("port 70000"))
        assertNotNull(Filter.check("ip 300.1.1.1"))
        assertNotNull(Filter.check("(tcp"))
        assertNotNull(Filter.check("tcp)"))
        assertNotNull(Filter.check("and udp"))
        assertNotNull(Filter.check("banana"))
        // digits of other scripts are not numbers (the JVM's toIntOrNull would take them)
        assertNotNull(Filter.check("port \u0664\u0664\u0663"))
        assertNotNull(Filter.check("\uff14\uff14\uff13"))
        assertNotNull(Filter.check("ip 1.2.3.\u0664"))
        assertNull(Filter.check("port +443"))
        assertNull(Filter.check(""))
        assertNull(Filter.check("host *.example.com"))
        assertEquals("udp port 7777 and (tcp or icmp)", Filter.normalize("  UDP  port 7777 and ( tcp or icmp ) "))
    }

    @Test
    fun hostFromDnsAnswerIncludingCname() {
        // api.example.com CNAME edge.cdn.net, A 198.51.100.9
        val dns = dnsResponse("api.example.com", cname = "edge.cdn.net", a = byteArrayOf(198.toByte(), 51, 100, 9))
        Hosts.dnsAnswers(dns, 0, dns.size)
        val p = pkt(6, "198.51.100.9", 443)
        assertTrue(m("host api.example.com", p))
        assertTrue(m("host example.com", p))      // parent domain covers subdomains
        assertTrue(m("host cdn.net", p))          // CNAME target too
        assertFalse(m("host other.com", p))
        assertFalse(m("host ample.com", p))       // suffix only on a label boundary
    }

    @Test
    fun everyPresetIsValidAndNormalized() {
        for (p in FilterPresets.all) {
            assertNull(p.name, Filter.check(p.filter))
            assertEquals(p.name, p.filter, Filter.normalize(p.filter))
        }
        assertTrue(m(FilterPresets.all.first { it.name == "Local network" }.filter, pkt(6, "192.168.1.5", 80)))
        assertFalse(m(FilterPresets.all.first { it.name == "Internet only" }.filter, pkt(6, "192.168.1.5", 80)))
        assertTrue(m(FilterPresets.all.first { it.name.startsWith("Game UDP") }.filter, udp7777))
    }

    @Test
    fun seenHostsListsAskedNamesMostRecentFirst() {
        val a = dnsResponse("a.example.com", cname = "edge.cdn.net", a = byteArrayOf(1, 2, 3, 4))
        val b = dnsResponse("b.example.com", cname = "edge2.cdn.net", a = byteArrayOf(1, 2, 3, 5))
        Hosts.dnsAnswers(a, 0, a.size)
        Hosts.dnsAnswers(b, 0, b.size)
        assertEquals(listOf("b.example.com", "a.example.com"), Hosts.recent())
    }

    @Test
    fun hostFromTlsSni() {
        val hello = clientHello("game.example.org")
        assertEquals("game.example.org", Hosts.sni(hello, 0, hello.size))
    }

    @Test
    fun adbArgsSetAndClearFilter() {
        val set = ControlArgs.apply(ClumsyConfig(), mapOf("filter" to "UDP  port 7777"))
        assertTrue(set.errors.isEmpty())
        assertEquals("udp port 7777", set.config.filter)
        val bad = ControlArgs.apply(set.config, mapOf("filter" to "udp port"))
        assertEquals(1, bad.errors.size)
        assertEquals("udp port 7777", bad.config.filter)
        assertEquals("", ControlArgs.apply(set.config, mapOf("filter" to "all")).config.filter)
        assertEquals("udp port 7777", ClumsyConfig.fromJson(set.config.toJson()).filter)
    }

    @Test
    fun pipelineOnlyImpairsMatchingPackets() {
        val out = CopyOnWriteArrayList<ByteArray>()
        Impairer.config = ClumsyConfig(filter = "tcp").with(Fn.DROP, FnSwitch(enabled = true, inbound = false))
            .copy(dropChance = 100.0)
        val p = Pipeline(Direction.OUTBOUND, "test") { out += it }.also { it.start() }
        repeat(5) { p.submit(PipelineTest.tcp(it)) }
        repeat(5) { p.submit(PipelineTest.udp(10 + it)) }
        Thread.sleep(300)
        p.stop()
        // every TCP packet dropped, every UDP packet untouched
        assertEquals(5, out.size)
        assertTrue(out.all { it[9].toInt() == 17 })
    }

    companion object {
        fun dnsResponse(q: String, cname: String, a: ByteArray): ByteArray {
            val b = java.io.ByteArrayOutputStream()
            fun u16(v: Int) { b.write(v shr 8); b.write(v and 0xFF) }
            fun name(n: String) { n.split('.').forEach { b.write(it.length); b.write(it.toByteArray()) }; b.write(0) }
            u16(0x1234); u16(0x8180); u16(1); u16(2); u16(0); u16(0)
            name(q); u16(1); u16(1)
            // answer 1: q CNAME cname (owner name as a pointer to the question at offset 12)
            u16(0xC00C); u16(5); u16(1); u16(0); u16(60)
            val c = java.io.ByteArrayOutputStream().apply {
                cname.split('.').forEach { write(it.length); write(it.toByteArray()) }; write(0)
            }.toByteArray()
            u16(c.size); b.write(c)
            // answer 2: cname A a (owner spelled out)
            name(cname); u16(1); u16(1); u16(0); u16(60); u16(4); b.write(a)
            return b.toByteArray()
        }

        fun clientHello(host: String): ByteArray {
            val h = host.toByteArray()
            val sniExt = java.io.ByteArrayOutputStream().apply {
                write(0); write(0)                                   // type server_name
                val listLen = 3 + h.size
                write((listLen + 2) shr 8); write((listLen + 2) and 0xFF)
                write(listLen shr 8); write(listLen and 0xFF)
                write(0); write(h.size shr 8); write(h.size and 0xFF); write(h)
            }.toByteArray()
            val body = java.io.ByteArrayOutputStream().apply {
                write(3); write(3)                                   // client version
                write(ByteArray(32))                                 // random
                write(0)                                             // session id
                write(0); write(2); write(0x13); write(0x01)         // one cipher suite
                write(1); write(0)                                   // compression: null
                write(sniExt.size shr 8); write(sniExt.size and 0xFF); write(sniExt)
            }.toByteArray()
            val hs = byteArrayOf(1, 0, (body.size shr 8).toByte(), body.size.toByte()) + body
            return byteArrayOf(0x16, 3, 1, (hs.size shr 8).toByte(), hs.size.toByte()) + hs
        }
    }
}
