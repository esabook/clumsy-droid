/*
 * Derived from ProxyVpnThread in ProxyPin (https://github.com/wanghongenpin/proxypin), Apache-2.0.
 * Changed: no proxy; packets from the tunnel pass the outbound impairment pipeline before
 * the userspace TCP/UDP stack, and packets to the tunnel pass the inbound one.
 */
package dev.clumsydroid.vpn

import android.os.ParcelFileDescriptor
import android.util.Log
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Pipeline
import dev.clumsydroid.vpn.socket.ClientPacketWriter
import dev.clumsydroid.vpn.socket.SocketNIODataService
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

class TunThread(tun: ParcelFileDescriptor) : Thread("clumsy-tun") {
    companion object {
        private const val TAG = "TunThread"
        const val MTU = 1500
    }

    @Volatile
    private var running = true

    private val tunIn = FileInputStream(tun.fileDescriptor).channel
    private val tunOut = FileOutputStream(tun.fileDescriptor)

    // Driven by the NIO thread, which produces most inbound packets: no hand-off between threads.
    private val inbound = Pipeline(Direction.INBOUND, "in", driven = true) { Capture.record(it); tunOut.write(it) }
    private val writer = ClientPacketWriter(inbound)
    private val nio = SocketNIODataService(writer, inbound)
    private val nioThread = Thread(nio, "clumsy-nio")
    private val handler = ConnectionHandler(ConnectionManager.instance, nio, writer).also { h ->
        nio.setMaintenance { h.sweep() }
    }
    private val outbound = Pipeline(Direction.OUTBOUND, "out") { handler.handlePacket(ByteBuffer.wrap(it)) }

    override fun run() {
        inbound.start()
        outbound.start()
        nioThread.start()
        val buf = ByteBuffer.allocate(MTU)
        try {
            while (running) {
                buf.clear()
                val n = tunIn.read(buf)
                if (n > 0) {
                    val packet = buf.array().copyOf(n)
                    Capture.record(packet)
                    outbound.submit(packet)
                }
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "tunnel read failed", e)
        } finally {
            shutdown()
        }
    }

    /** Resets every open connection, as when the device changes network. */
    fun cutAll() = handler.resetAll()

    /** Whether IPv6 goes out to the network, or is dropped with AAAA answered empty. */
    var ipv6Upstream: Boolean
        get() = handler.ipv6Upstream
        set(v) { handler.ipv6Upstream = v }

    fun stopThread() {
        running = false
        interrupt()
        try {
            tunIn.close()
        } catch (_: Exception) {
        }
        shutdown()
    }

    @Synchronized
    private fun shutdown() {
        outbound.stop()
        inbound.stop()
        nio.shutdown()
        nioThread.interrupt()
        handler.shutdown()
        ConnectionManager.instance.closeAll()
    }
}
