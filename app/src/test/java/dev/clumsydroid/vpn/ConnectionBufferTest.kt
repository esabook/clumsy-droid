package dev.clumsydroid.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress

/** The receive buffer cut into segments must give the same bytes as the stream it replaced. */
class ConnectionBufferTest {

    private fun connection() = Connection(
        Protocol.TCP, InetAddress.getByName("10.0.0.1"), 40000,
        InetAddress.getByName("93.184.216.34"), 443,
        object : dev.clumsydroid.vpn.socket.CloseableConnection {
            override fun closeConnection(connection: Connection) {}
        },
    )

    /** The old ByteArrayOutputStream version, kept here as the reference. */
    private class Reference {
        val stream = ByteArrayOutputStream()
        fun add(b: ByteArray, off: Int, len: Int) = stream.write(b, off, len)
        fun take(max: Int): ByteArray {
            var data = stream.toByteArray()
            stream.reset()
            if (data.size > max) {
                stream.write(data, max, data.size - max)
                data = data.copyOf(max)
            }
            return data
        }
        fun has() = stream.size() > 0
    }

    @Test
    fun emptyBufferHasNothing() {
        val c = connection()
        assertFalse(c.hasReceivedData())
        assertEquals(0, c.getReceivedData(1460).size)
    }

    @Test
    fun cutsOneReadIntoSegmentsInOrder() {
        val c = connection()
        val read = ByteArray(65535) { (it * 31).toByte() }
        c.addReceivedData(read, 0, read.size)
        val out = ByteArrayOutputStream()
        var segments = 0
        while (c.hasReceivedData()) {
            val s = c.getReceivedData(1460)
            assertTrue(s.size in 1..1460)
            out.write(s); segments++
        }
        assertArrayEquals(read, out.toByteArray())
        assertEquals((65535 + 1459) / 1460, segments)
    }

    @Test
    fun matchesTheOldStreamUnderRandomAddsAndTakes() {
        val r = java.util.Random(5)
        val c = connection()
        val ref = Reference()
        val src = ByteArray(70000) { r.nextInt().toByte() }
        repeat(20000) {
            if (r.nextInt(3) == 0) {
                val len = r.nextInt(5000)
                val off = r.nextInt(src.size - len)
                c.addReceivedData(src, off, len)
                ref.add(src, off, len)
            } else {
                val max = 1 + r.nextInt(3000)
                assertArrayEquals(ref.take(max), c.getReceivedData(max))
            }
            assertEquals(ref.has(), c.hasReceivedData())
        }
    }
}
