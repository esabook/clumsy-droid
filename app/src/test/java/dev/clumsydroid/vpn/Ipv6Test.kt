package dev.clumsydroid.vpn

import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Filter
import dev.clumsydroid.impair.Hosts
import dev.clumsydroid.impair.PacketInfo
import dev.clumsydroid.vpn.transport.protocol.IPHeader
import dev.clumsydroid.vpn.transport.protocol.IPPacketFactory
import dev.clumsydroid.vpn.transport.protocol.TCPHeader
import dev.clumsydroid.vpn.transport.protocol.TCPPacketFactory
import dev.clumsydroid.vpn.transport.protocol.UDPPacketFactory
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

    private fun tcpSyn(srcPort: Int, dstPort: Int, seq: Int): ByteArray =
        ByteBuffer.allocate(20).putShort(srcPort.toShort()).putShort(dstPort.toShort()).putInt(seq).putInt(0)
            .put((5 shl 4).toByte()).put(0x02).putShort(65535.toShort()).putShort(0).putShort(0).array()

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
    fun parsesIpv6HeaderAndSkipsExtensionHeaders() {
        val syn = tcpSyn(40000, 443, 1000)
        val hopByHop = ByteArray(8).also { it[0] = 6 } // next header TCP, length 0 (8 bytes)
        val buf = ByteBuffer.wrap(v6(6, syn, ext = hopByHop))
        val ip = IPPacketFactory.createIPHeader(buf)!!
        assertTrue(ip.isV6)
        assertEquals(6, ip.protocol)
        assertEquals(48, buf.position())
        assertEquals(InetAddress.getByName("2001:db8::7"), ip.destination)
        assertEquals(443, TCPPacketFactory.createTCPHeader(buf).getDestinationPort())

        val fragment = ByteArray(8).also { it[0] = 6 }
        val frag = v6(6, syn).also { it[6] = 44 } + fragment
        assertNull(IPPacketFactory.createIPHeader(ByteBuffer.wrap(frag)))
        assertNull(IPPacketFactory.createIPHeader(ByteBuffer.wrap(byteArrayOf(0x50, 0, 0, 0) + ByteArray(40))))
    }

    @Test
    fun synAckOverIpv6HasValidChecksum() {
        val buf = ByteBuffer.wrap(v6(6, tcpSyn(40000, 443, 1000)))
        val ip = IPPacketFactory.createIPHeader(buf)!!
        val tcp = TCPPacketFactory.createTCPHeader(buf)
        val reply = TCPPacketFactory.createSynAckPacketData(ip, tcp).buffer
        assertEquals(6, reply[0].toInt() shr 4)
        assertEquals(64, reply.size) // TCP header with the MSS option
        assertEquals(24, ((reply[4].toInt() and 0xFF) shl 8) or (reply[5].toInt() and 0xFF)) // payload length
        assertArrayEquals(server, reply.copyOfRange(8, 24))
        assertArrayEquals(client, reply.copyOfRange(24, 40))
        assertTrue(verifies(reply, 40, 6))
        val back = PacketInfo.parse(reply)!!
        assertTrue(back.isV6 && back.isTcp)
        assertEquals(1001L, TCPPacketFactory.createTCPHeader(ByteBuffer.wrap(reply, 40, 24)).ackNumber)

        val data = TCPPacketFactory.createResponsePacketData(ip, tcp, "hello".toByteArray(), true, 1, 2, 0, 0)
        assertTrue(verifies(data, 40, 6))
        val rst = TCPPacketFactory.createRstTo(ip, tcp, 5, 6)
        assertTrue(verifies(rst, 40, 6))
    }

    @Test
    fun udpRepliesCarryChecksumsOnBothVersions() {
        val q = v6(17, udp(5353, 53, "query".toByteArray()))
        val buf = ByteBuffer.wrap(q)
        val ip = IPPacketFactory.createIPHeader(buf)!!
        val u = UDPPacketFactory.createUDPHeader(buf)
        val r = UDPPacketFactory.createResponsePacket(ip, u, "answer!".toByteArray())
        assertEquals(40 + 8 + 7, r.size)
        assertTrue(verifies(r, 40, 17))
        assertEquals(53, ((r[40].toInt() and 0xFF) shl 8) or (r[41].toInt() and 0xFF))

        val v4 = ByteBuffer.allocate(20 + 8 + 3).put(0x45).put(0).putShort(31).putInt(0).put(64).put(17).putShort(0)
            .put(byteArrayOf(10, 111, 222.toByte(), 1)).put(byteArrayOf(8, 8, 8, 8)).put(udp(5000, 53, "abc".toByteArray())).array()
        val b4 = ByteBuffer.wrap(v4)
        val ip4 = IPPacketFactory.createIPHeader(b4)!!
        val r4 = UDPPacketFactory.createResponsePacket(ip4, UDPPacketFactory.createUDPHeader(b4), "xy".toByteArray())
        assertTrue(verifies(r4, 20, 17))
        assertFalse(ip4.isV6)
    }

    @Test
    fun icmpv6EchoReply() {
        val echo = byteArrayOf(128.toByte(), 0, 0, 0, 0, 7, 0, 1, 'p'.code.toByte(), 'i'.code.toByte())
        val buf = ByteBuffer.wrap(v6(58, echo))
        val ip = IPPacketFactory.createIPHeader(buf)!!
        val reply = ConnectionHandler.echoReplyV6(ip, echo)
        assertEquals(129, reply[40].toInt() and 0xFF)
        assertArrayEquals(echo.copyOfRange(4, echo.size), reply.copyOfRange(44, reply.size))
        assertTrue(verifies(reply, 40, 58))
        assertArrayEquals(client, reply.copyOfRange(24, 40))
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

    @Test
    fun synAckAdvertisesMssAndClientMssIsRead() {
        val opts = byteArrayOf(1, 1, 4, 2, 2, 4, 0x05, 0xA0.toByte()) // NOP NOP SACK-permitted MSS 1440
        val syn = ByteBuffer.allocate(28).putShort(40000.toShort()).putShort(443).putInt(1).putInt(0)
            .put((7 shl 4).toByte()).put(0x02).putShort(65535.toShort()).putShort(0).putShort(0).put(opts).array()
        val buf = ByteBuffer.wrap(v6(6, syn))
        val ip = IPPacketFactory.createIPHeader(buf)!!
        val tcp = TCPPacketFactory.createTCPHeader(buf)
        assertEquals(1440, tcp.mssOption())
        val reply = TCPPacketFactory.createSynAckPacketData(ip, tcp).buffer
        assertEquals(40 + 24, reply.size)
        assertEquals(6, (reply[52].toInt() and 0xFF) shr 4) // data offset: 6 words
        assertArrayEquals(byteArrayOf(2, 4, 0x05, 0xA0.toByte()), reply.copyOfRange(60, 64)) // 1500 - 40 - 20
        assertTrue(verifies(reply, 40, 6))
        assertEquals(0, TCPPacketFactory.createTCPHeader(ByteBuffer.wrap(tcpSyn(1, 2, 3))).mssOption())
    }

    @Test
    fun ipv4HeaderStillRoundTrips() {
        val v4 = ByteBuffer.allocate(40).put(0x45).put(0).putShort(40).putShort(0x1234).putShort(0x4000).put(64).put(6)
            .putShort(0).put(byteArrayOf(10, 111, 222.toByte(), 1)).put(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))
            .put(tcpSyn(40000, 80, 5)).array()
        val buf = ByteBuffer.wrap(v4)
        val ip: IPHeader = IPPacketFactory.createIPHeader(buf)!!
        assertEquals(20, buf.position())
        assertEquals("93.184.216.34", ip.destination.hostAddress)
        val tcp: TCPHeader = TCPPacketFactory.createTCPHeader(buf)
        val reply = TCPPacketFactory.createSynAckPacketData(ip, tcp).buffer
        assertEquals(0x45, reply[0].toInt())
        assertTrue(verifies(reply, 20, 6))
        // IPv4 header checksum
        var sum = 0
        for (i in 0 until 20 step 2) sum += ((reply[i].toInt() and 0xFF) shl 8) or (reply[i + 1].toInt() and 0xFF)
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        assertEquals(0xFFFF, sum)
    }
}
