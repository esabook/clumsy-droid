package dev.clumsydroid.vpn

import dev.clumsydroid.vpn.ConnectionHandler.Companion.seqDiff
import dev.clumsydroid.vpn.socket.ClientPacketWriter
import dev.clumsydroid.vpn.transport.protocol.TCPPacketFactory
import java.nio.channels.SelectionKey
import kotlin.math.abs

/**
 * Sends the server's data to the app as TCP would: within the window the app advertises, kept
 * until acknowledged and retransmitted when it is not (RFC 6298 timer, fast retransmit after
 * three duplicate ACKs, a probe when the window is closed), with the FIN after the last byte.
 *
 * The stack used to push everything it read at once and never resend: whatever went past the
 * app's window (a burst after a late, "dropped" segment; 64 KB without window scaling) was
 * thrown away by the app's kernel, and the download stalled for good.
 *
 * Every function runs with the session locked.
 */
object TcpSender {
    /** Most data held for one session; upstream reads wait while it is full. */
    const val MAX_BUFFER = 1 shl 20
    private const val MIN_RTO = 200L
    private const val MAX_RTO = 60_000L

    private fun now() = System.nanoTime() / 1_000_000

    private fun mss(c: Connection) = c.maxSegmentSize.takeIf { it > 0 } ?: 536

    /** The sequence number of the first unacknowledged data byte. */
    private fun dataUna(c: Connection) = (c.sendUnAck + if (c.synAcked) 0 else 1) and 0xFFFFFFFFL

    /** Sends what the window allows, then the FIN once all is sent; keeps reads in step. */
    fun pump(c: Connection, w: ClientPacketWriter) {
        val ip = c.lastIpHeader ?: return
        val tcp = c.lastTcpHeader ?: return
        val mss = mss(c)
        val now = now()
        while (c.hasReceivedData() && !c.serverFin) {
            val inFlight = c.unackedCount()
            val room = c.clientWnd - inFlight
            if (room <= 0) break
            // No small segments while others are in flight (silly window avoidance).
            if (room < mss && inFlight > 0) break
            val data = c.getReceivedData(minOf(mss.toLong(), room).toInt())
            val seq = c.sendNext and 0xFFFFFFFFL
            c.sendNext = (seq + data.size) and 0xFFFFFFFFL
            w.write(
                TCPPacketFactory.createResponsePacketData(
                    ip, tcp, data, !c.hasReceivedData(), c.recSequence, seq,
                    c.timestampSender, c.timestampReplyTo
                )
            )
            if (c.timedEnd < 0) { c.timedEnd = c.sendNext; c.timedAt = now }
            if (c.rtxAt == 0L) c.rtxAt = now + c.rto
        }
        if (c.upEof && !c.serverFin && !c.hasReceivedData()) {
            c.finSeq = c.sendNext and 0xFFFFFFFFL
            w.write(TCPPacketFactory.createFinData(ip, tcp, c.recSequence, c.finSeq, c.timestampSender, c.timestampReplyTo))
            c.sendNext = (c.finSeq + 1) and 0xFFFFFFFFL
            c.serverFin = true
            if (c.rtxAt == 0L) c.rtxAt = now + c.rto
        }
        // Data waiting behind a closed window: the timer sends a probe.
        if (c.hasReceivedData() && c.unackedCount() == 0 && c.rtxAt == 0L) c.rtxAt = now + c.rto
        updateReads(c)
    }

    /** Upstream reads while there is room for what they bring, and until the server's end. */
    fun updateReads(c: Connection) {
        if (c.upEof || c.isAbortingConnection) c.unsubscribeKey(SelectionKey.OP_READ)
        else if (c.bufferedCount() >= MAX_BUFFER) c.unsubscribeKey(SelectionKey.OP_READ)
        else c.subscribeKey(SelectionKey.OP_READ)
    }

    /** A segment from the app with ACK set: [wnd] is its raw window field. */
    fun onAck(c: Connection, ack: Long, wnd: Int, hasData: Boolean, w: ClientPacketWriter) {
        val now = now()
        val acked = seqDiff(ack, c.sendUnAck)
        val outstanding = seqDiff(c.sendNext, c.sendUnAck)
        val window = wnd.toLong() shl c.clientWs
        if (acked > 0 && acked <= outstanding) {
            var data = acked
            if (!c.synAcked) { c.synAcked = true; data -= 1 }
            if (c.serverFin && !c.finAcked && seqDiff(ack, c.sendNext) == 0) { c.finAcked = true; data -= 1 }
            c.ackReceivedData(data)
            c.sendUnAck = ack and 0xFFFFFFFFL
            if (c.timedEnd >= 0 && seqDiff(ack, c.timedEnd) >= 0) {
                sample(c, (now - c.timedAt).toDouble())
                c.timedEnd = -1
            }
            c.dupAcks = 0
            c.clientWnd = window
            val pending = c.unackedCount() > 0 || (c.serverFin && !c.finAcked)
            c.rtxAt = if (pending) now + c.rto else 0L
        } else if (acked == 0) {
            if (!hasData && window == c.clientWnd && c.unackedCount() > 0) {
                if (++c.dupAcks == 3) retransmit(c, w)
            }
            c.clientWnd = window // a window update
        }
        pump(c, w)
    }

    /** RFC 6298 with Karn's rule (only segments sent once are timed). */
    private fun sample(c: Connection, r: Double) {
        if (c.srtt < 0) {
            c.srtt = r
            c.rttvar = r / 2
        } else {
            c.rttvar = 0.75 * c.rttvar + 0.25 * abs(c.srtt - r)
            c.srtt = 0.875 * c.srtt + 0.125 * r
        }
        c.rto = (c.srtt + maxOf(4 * c.rttvar, 1.0)).toLong().coerceIn(MIN_RTO, MAX_RTO)
    }

    /** Sends the oldest unacknowledged segment again, or the FIN, or a window probe. */
    private fun retransmit(c: Connection, w: ClientPacketWriter) {
        val ip = c.lastIpHeader ?: return
        val tcp = c.lastTcpHeader ?: return
        c.timedEnd = -1
        when {
            c.unackedCount() > 0 -> {
                val data = c.unackedData(mss(c))
                w.write(
                    TCPPacketFactory.createResponsePacketData(
                        ip, tcp, data, true, c.recSequence, dataUna(c), c.timestampSender, c.timestampReplyTo
                    )
                )
            }
            c.serverFin && !c.finAcked ->
                w.write(TCPPacketFactory.createFinData(ip, tcp, c.recSequence, c.finSeq, c.timestampSender, c.timestampReplyTo))
            c.hasReceivedData() -> {
                // The window is closed: one byte past it; the app answers with its window.
                val data = c.getReceivedData(1)
                val seq = c.sendNext and 0xFFFFFFFFL
                c.sendNext = (seq + 1) and 0xFFFFFFFFL
                w.write(
                    TCPPacketFactory.createResponsePacketData(
                        ip, tcp, data, true, c.recSequence, seq, c.timestampSender, c.timestampReplyTo
                    )
                )
            }
        }
    }

    /** The retransmission timer: fires when due, backing off each time. */
    fun onTimer(c: Connection, w: ClientPacketWriter) {
        val now = now()
        if (c.rtxAt == 0L || now < c.rtxAt) return
        if (c.unackedCount() == 0 && !(c.serverFin && !c.finAcked) && !c.hasReceivedData()) {
            c.rtxAt = 0L
            return
        }
        retransmit(c, w)
        c.rto = minOf(c.rto * 2, MAX_RTO)
        c.rtxAt = now + c.rto
    }

    /** Milliseconds until [c]'s timer fires, or -1 if it is off. */
    fun dueIn(c: Connection): Long = if (c.rtxAt == 0L) -1 else maxOf(0L, c.rtxAt - now())
}
