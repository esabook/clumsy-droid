package dev.clumsydroid.vpn

import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Pipeline
import dev.clumsydroid.vpn.socket.ClientPacketWriter
import dev.clumsydroid.vpn.socket.SocketNIODataService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The userspace TCP stack's closing, end to end: a local server, the real NIO thread, and
 * packets as the app would send them.
 */
class TcpCloseTest {
    private val toApp = CopyOnWriteArrayList<ByteArray>()
    private lateinit var inbound: Pipeline
    private lateinit var nio: SocketNIODataService
    private lateinit var nioThread: Thread
    private lateinit var handler: ConnectionHandler

    @Before
    fun setUp() {
        ConnectionManager.instance.closeAll()
        inbound = Pipeline(Direction.INBOUND, "in", driven = true) { toApp += it }
        val writer = ClientPacketWriter(inbound)
        nio = SocketNIODataService(writer, inbound)
        nioThread = Thread(nio, "test-nio").apply { start() }
        handler = ConnectionHandler(ConnectionManager.instance, nio, writer)
    }

    @After
    fun tearDown() {
        nio.shutdown()
        nioThread.join(2000)
        handler.shutdown()
        ConnectionManager.instance.closeAll()
    }

    private class Seg(val flags: Int, val seq: Long, val ack: Long, val data: ByteArray)

    private fun seg(p: ByteArray): Seg {
        val b = ByteBuffer.wrap(p)
        val ihl = (p[0].toInt() and 0xF) * 4
        val off = ((p[ihl + 12].toInt() and 0xFF) shr 4) * 4
        val total = b.getShort(2).toInt() and 0xFFFF
        return Seg(
            p[ihl + 13].toInt() and 0xFF,
            b.getInt(ihl + 4).toLong() and 0xFFFFFFFFL,
            b.getInt(ihl + 8).toLong() and 0xFFFFFFFFL,
            p.copyOfRange(ihl + off, total),
        )
    }

    /** IPv4 + TCP from the app (127.0.0.1:[src]) to the server; checksums are not checked. */
    private fun packet(src: Int, dst: Int, flags: Int, seq: Long, ack: Long, data: ByteArray = ByteArray(0), window: Int = 65535): ByteBuffer {
        val opts = if (flags and SYN != 0) byteArrayOf(2, 4, 0x05, 0xB4.toByte()) else ByteArray(0)
        val tcpLen = 20 + opts.size
        val b = ByteBuffer.allocate(20 + tcpLen + data.size)
        b.put(0x45).put(0).putShort((20 + tcpLen + data.size).toShort()).putShort(1).putShort(0)
            .put(64).put(6).putShort(0).put(byteArrayOf(127, 0, 0, 1)).put(byteArrayOf(127, 0, 0, 1))
        b.putShort(src.toShort()).putShort(dst.toShort()).putInt(seq.toInt()).putInt(ack.toInt())
            .put(((tcpLen / 4) shl 4).toByte()).put(flags.toByte()).putShort(window.toShort())
            .putShort(0).putShort(0).put(opts).put(data)
        return b.flip() as ByteBuffer
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5000
        while (!cond()) {
            check(System.currentTimeMillis() < until) { "timed out waiting for $what; got ${toApp.map { seg(it).flags }}" }
            Thread.sleep(10)
        }
    }

    /** The handshake; returns (our next seq, the server's next seq). */
    private fun connect(src: Int, port: Int): Pair<Long, Long> {
        handler.handlePacket(packet(src, port, SYN, 1000, 0))
        waitFor("SYN-ACK") { toApp.any { seg(it).flags and SYN != 0 } }
        val synAck = seg(toApp.first { seg(it).flags and SYN != 0 })
        toApp.clear()
        val srv = synAck.seq + 1
        handler.handlePacket(packet(src, port, ACK, 1001, srv))
        return 1001L to srv
    }

    @Test
    fun theServerAnswersAfterTheAppsFin() {
        // The server reads the request to its end, then answers: only with half-close does the
        // answer come back (the old stack closed the upstream socket on the app's FIN).
        val server = ServerSocket(0)
        val srv = thread {
            server.accept().use { c ->
                val req = c.getInputStream().readBytes()
                c.getOutputStream().write("got ${String(req)}".toByteArray())
            }
        }
        val port = server.localPort
        val (seq, ack) = connect(40001, port)
        handler.handlePacket(packet(40001, port, ACK or PSH, seq, ack, "hello".toByteArray()))
        handler.handlePacket(packet(40001, port, ACK or FIN, seq + 5, ack))

        waitFor("the answer and the server's FIN") { toApp.any { seg(it).flags and FIN != 0 } }
        val segs = toApp.map(::seg)
        val body = segs.filter { it.data.isNotEmpty() }.fold(ByteArray(0)) { a, s -> a + s.data }
        assertEquals("got hello", String(body))
        assertTrue("our FIN was acknowledged", segs.any { it.ack == seq + 6 })
        val fin = segs.first { it.flags and FIN != 0 }
        assertEquals(ack + 9, fin.seq)
        srv.join(2000)
        server.close()

        // The app ACKs our FIN: the session is over and remembered.
        toApp.clear()
        handler.handlePacket(packet(40001, port, ACK, seq + 6, fin.seq + 1))
        waitFor("the session to end") { ConnectionManager.instance.connections().isEmpty() }
    }

    @Test
    fun lateSegmentsOfAnEndedSessionGetNoRst() {
        val server = ServerSocket(0)
        val srv = thread { server.accept().use { c -> c.getOutputStream().write(ByteArray(3000) { 7 }) } }
        val port = server.localPort
        val (seq, ack) = connect(40002, port)
        handler.handlePacket(packet(40002, port, ACK or PSH, seq, ack, "x".toByteArray()))
        waitFor("the server's FIN") { toApp.any { seg(it).flags and FIN != 0 } }
        val fin = seg(toApp.first { seg(it).flags and FIN != 0 })
        assertEquals(ack + 3000, fin.seq)
        // The app closes too, and the session ends.
        handler.handlePacket(packet(40002, port, ACK or FIN, seq + 1, fin.seq + 1))
        waitFor("the session to end") { ConnectionManager.instance.connections().isEmpty() }
        toApp.clear()
        // A late copy of an earlier ACK (held back by lag, or a duplicate): no RST.
        handler.handlePacket(packet(40002, port, ACK, seq + 1, ack + 1460))
        Thread.sleep(200)
        assertFalse("no RST to a late segment", toApp.any { seg(it).flags and RST != 0 })
        // A port nobody used gets one, as before.
        handler.handlePacket(packet(40003, port, ACK, 5, 5))
        waitFor("an RST for an unknown session") { toApp.any { seg(it).flags and RST != 0 } }
        srv.join(2000)
        server.close()
    }

    /**
     * A download the app takes slowly, through a small window and with a segment lost: nothing
     * is sent past the window, the lost segment comes again, and every byte arrives in order.
     */
    @Test
    fun theWindowIsFollowedAndALostSegmentIsSentAgain() {
        val size = 60_000
        val body = ByteArray(size) { (it * 7).toByte() }
        val server = ServerSocket(0)
        val srv = thread { server.accept().use { c -> c.getInputStream().read(); c.getOutputStream().write(body) } }
        val port = server.localPort
        val (seq, ack0) = connect(40005, port)
        val window = 8 * 1460
        handler.handlePacket(packet(40005, port, ACK or PSH, seq, ack0, "x".toByteArray(), window))
        val got = java.io.ByteArrayOutputStream()
        var acked = ack0
        var lostOnce = false
        val until = System.currentTimeMillis() + 10_000
        while (got.size() < size) {
            check(System.currentTimeMillis() < until) { "stalled at ${got.size()} of $size" }
            Thread.sleep(20)
            val segs = toApp.map(::seg).filter { it.data.isNotEmpty() }
            toApp.clear()
            for (s in segs) {
                val end = s.seq + s.data.size
                assertTrue("sent past the window: ${end - acked} > $window", end - acked <= window)
                // The first segment after 10 KB is "lost" once: the app never sees it.
                if (!lostOnce && s.seq - ack0 >= 10_000) { lostOnce = true; continue }
                if (s.seq == acked) { got.write(s.data); acked = end }
            }
            handler.handlePacket(packet(40005, port, ACK, seq + 1, acked, window = window))
        }
        assertTrue(lostOnce)
        assertTrue("every byte, in order", body.contentEquals(got.toByteArray()))
        srv.join(2000)
        server.close()
    }

    @Test
    fun idleUdpSessionsAreClosed() {
        val manager = ConnectionManager.instance
        val loop = java.net.InetAddress.getLoopbackAddress()
        val dns = manager.createUDPConnection(loop, 53, loop, 50000)
        val other = manager.createUDPConnection(loop, 7777, loop, 50001)
        val now = System.currentTimeMillis()
        dns.lastSeen = now - ConnectionHandler.DNS_IDLE_MS
        other.lastSeen = now - ConnectionHandler.DNS_IDLE_MS
        handler.sweep(now)
        assertEquals(listOf(other), manager.connections())
        assertFalse(dns.channel!!.isOpen)
    }

    @Test
    fun ipv4FragmentsAreDropped() {
        val p = packet(40004, 9, ACK, 1, 1).array()
        p[6] = 0x20 // more fragments
        assertTrue(dev.clumsydroid.vpn.transport.protocol.IPPacketFactory.createIPHeader(ByteBuffer.wrap(p))!!.isFragment)
        handler.handlePacket(ByteBuffer.wrap(p))
        Thread.sleep(100)
        assertTrue("dropped, not answered", toApp.isEmpty())
    }

    private companion object {
        const val FIN = 0x01
        const val SYN = 0x02
        const val RST = 0x04
        const val PSH = 0x08
        const val ACK = 0x10
    }
}
