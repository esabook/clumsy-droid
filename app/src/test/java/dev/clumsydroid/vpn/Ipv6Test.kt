package dev.clumsydroid.vpn

import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Filter
import dev.clumsydroid.impair.Hosts
import dev.clumsydroid.impair.PacketInfo
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.ByteBuffer

class Ipv6Test {
    private val client = InetAddress.getByName("fd00:111:222::1").address
    private val server = InetAddress.getByName("2001:db8::7").address

    @After
    fun tearDown() = Hosts.clear()

    /** An IPv6 packet: fixed header, [ext] extension bytes (next header in [extNext]), then [l4]. */
    private fun v6(proto: Int, l4: ByteArray, src: ByteArray = client, dst: ByteArray = server, ext: ByteArray? = null): ByteArray {
        val b = ByteBuffer.allocate(40 + (ext?.size ?: 0) + l4.size)
        b.putInt(6 shl 28)
        b.putShort(((ext?.size ?: 0) + l4.size).toShort())
        b.put((if (ext != null) 0 else proto).toByte())
        b.put(64)
        b.put(src); b.put(dst)
        ext?.let { b.put(it) }
        b.put(l4)
        return b.array()
    }

    private fun udp(srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).putShort(srcPort.toShort()).putShort(dstPort.toShort())
            .putShort((8 + payload.size).toShort()).putShort(0).put(payload).array()

    /** Ones' complement sum over the pseudo-header and segment: a correct checksum gives 0xFFFF. */
    private fun verifies(pkt: ByteArray, l4At: Int, proto: Int): Boolean {
        val v6 = pkt[0].toInt() shr 4 == 6
        val (sAt, aLen) = if (v6) 8 to 16 else 12 to 4
        val len = pkt.size - l4At
        var sum = 0L
        fun w(i: Int) = ((pkt[i].toInt() and 0xFF) shl 8) or (if (i + 1 < pkt.size) pkt[i + 1].toInt() and 0xFF else 0)
        for (i in sAt until sAt + 2 * aLen step 2) sum += w(i)
        sum += proto + len
        for (i in l4At until pkt.size step 2) sum += w(i)
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum == 0xFFFFL
    }

    @Test
    fun impairmentsAndFilterSeeIpv6() {
        val pkt = v6(17, udp(5000, 7777, ByteArray(10) { it.toByte() }))
        val info = PacketInfo.parse(pkt)!!
        assertTrue(info.isUdp && info.isV6)
        assertEquals(48, info.payloadOffset)
        PacketInfo.tamper(pkt, info, 0)
        PacketInfo.fixTransportChecksum(pkt, info)
        assertTrue(verifies(pkt, 40, 17))

        val out = Filter.remoteOf(pkt, Direction.OUTBOUND)!!
        assertArrayEquals(server, out.ip)
        assertEquals(7777, out.port)
        assertTrue(Filter.parse("ip 2001:db8::/32 and udp 7777").matches(out))
        assertTrue(Filter.parse("2001:db8::7").matches(out))
        assertFalse(Filter.parse("ip 2001:db9::/32").matches(out))
        assertFalse(Filter.parse("ip 0.0.0.0/0").matches(out)) // an IPv4 net never matches IPv6
        assertTrue(Filter.parse("not ip 10.0.0.0/8").matches(out))
        assertTrue(Filter.parse("icmp").matches(Filter.Packet(58, server, -1)))
        val inbound = Filter.remoteOf(pkt, Direction.INBOUND)!!
        assertArrayEquals(client, inbound.ip)
    }

    @Test
    fun parsesIpv6Literals() {
        fun hex(s: String) = Filter.ipv6(s)?.joinToString("") { "%02x".format(it) }
        assertEquals("20010db8000000000000000000000007", hex("2001:db8::7"))
        assertEquals("00000000000000000000000000000000", hex("::"))
        assertEquals("00000000000000000000ffffc0000201", hex("::ffff:192.0.2.1"))
        assertEquals("fe800000000000000000000000000001", hex("FE80:0:0:0:0:0:0:1".lowercase()))
        for (bad in listOf("1::2::3", "12345::", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "::g", "example.com", "1.2.3.4"))
            assertNull(bad, Filter.ipv6(bad))
        assertNotNull(Filter.check("ip 2001:db8::/129"))
        assertNotNull(Filter.check("ip 10.0.0.0/33"))
        assertNull(Filter.check("ip ::1/128 or ip 2001:db8::/32"))
    }

    @Test
    fun hostsLearnAaaaRecordsAndIpv6Sni() {
        // response: example.com AAAA 2001:db8::7
        val name = byteArrayOf(7) + "example".toByteArray() + byteArrayOf(3) + "com".toByteArray() + byteArrayOf(0)
        val dns = ByteBuffer.allocate(12 + name.size + 4 + 2 + 10 + 16)
            .putShort(1).putShort(0x8180.toShort()).putShort(1).putShort(1).putShort(0).putShort(0)
            .put(name).putShort(28).putShort(1)
            .putShort(0xC00C.toShort()).putShort(28).putShort(1).putInt(60).putShort(16).put(server).array()
        Hosts.dnsAnswers(dns, 0, dns.size)
        assertEquals(setOf("example.com"), Hosts.namesOf(server))
        assertTrue(Filter.parse("host example.com").matches(Filter.Packet(6, server, 443)))
        assertFalse(Filter.parse("host example.com").matches(Filter.Packet(6, client, 443)))
    }
}
