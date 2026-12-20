/*
 * Derived from ProxyPin (https://github.com/wanghongenpin/proxypin), Apache-2.0.
 * Changes for clumsy-droid:
 *  - no proxy redirection: every TCP session connects straight to its destination;
 *  - strict in-order TCP receive (the original accepted any seq >= expected, which silently
 *    corrupted the stream once segments were dropped or reordered on purpose);
 *  - pure ACKs no longer move the receive sequence;
 *  - RST is handled before any other flag, and aborts the upstream socket with an RST too;
 *  - IPv6 as well as IPv4; when the network has no IPv6, IPv6 packets are dropped and DNS
 *    AAAA queries are answered empty, so apps go straight to IPv4;
 *  - half-close: a FIN from the app shuts down only the upstream socket's sending side, and
 *    the server's answer still comes back; the session ends when both sides have closed;
 *  - ended sessions are remembered for a while (TIME-WAIT) and their late segments ignored,
 *    not answered with an RST; idle sessions are closed (sweep); IPv4 fragments are dropped.
 */
package dev.clumsydroid.vpn

import android.util.Log
import dev.clumsydroid.vpn.Connection.Companion.getConnectionKey
import dev.clumsydroid.vpn.socket.ClientPacketWriter
import dev.clumsydroid.vpn.socket.SocketNIODataService
import dev.clumsydroid.vpn.transport.icmp.ICMPPacket
import dev.clumsydroid.vpn.transport.icmp.ICMPPacketFactory
import dev.clumsydroid.vpn.transport.protocol.IPHeader
import dev.clumsydroid.vpn.transport.protocol.IPPacketFactory
import dev.clumsydroid.vpn.transport.protocol.TCPHeader
import dev.clumsydroid.vpn.transport.protocol.TCPPacketFactory
import dev.clumsydroid.vpn.transport.protocol.UDPHeader
import dev.clumsydroid.vpn.transport.protocol.UDPPacketFactory
import dev.clumsydroid.vpn.util.PacketUtil
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Handles packets the VPN clients send. Must be called from a single thread. */
class ConnectionHandler(
    private val manager: ConnectionManager,
    private val nioService: SocketNIODataService,
    private val writer: ClientPacketWriter
) {
    companion object {
        private const val TAG = "ConnectionHandler"

        /** The ICMPv6 echo reply (type 129) to [request], the ICMPv6 message from the client. */
        fun echoReplyV6(ipHeader: IPHeader, request: ByteArray): ByteArray {
            val ip = ipHeader.copy()
            ip.flip()
            ip.timeToLive = 64
            ip.totalLength = IPHeader.IPV6_HEADER_SIZE + request.size
            val icmp = request.copyOf()
            icmp[0] = 129.toByte()
            icmp[1] = 0
            icmp[2] = 0
            icmp[3] = 0
            PacketUtil.transportChecksum(icmp, 0, icmp.size, ip.sourceIP, ip.destinationIP, 58).copyInto(icmp, 2)
            return ip.toBytes() + icmp
        }

        /** Signed distance between two 32-bit TCP sequence numbers, wrap-around safe. */
        fun seqDiff(a: Long, b: Long): Int = (a - b).toInt()

        const val TIME_WAIT_MS = 60_000L
        const val UDP_IDLE_MS = 120_000L
        const val DNS_IDLE_MS = 10_000L
        /** A closing TCP session (one side has sent its FIN) with no traffic for this long. */
        const val CLOSING_IDLE_MS = 120_000L
        /** An open TCP session with no traffic either way for this long (Linux keepalive's
         *  default): the app may have gone with its RST really dropped on the way out. */
        const val OPEN_IDLE_MS = 2 * 3600 * 1000L
    }

    private var lastSweep = 0L

    /**
     * Run by the NIO thread: retransmission timers that are due, and about once a second the
     * [sweep]. Returns how long it may sleep, in milliseconds.
     */
    fun tick(): Long {
        val nowWall = System.currentTimeMillis()
        if (nowWall - lastSweep >= 1000) {
            lastSweep = nowWall
            sweep(nowWall)
        }
        var next = 1000 - (nowWall - lastSweep)
        for (c in manager.connections()) {
            if (c.protocol != Protocol.TCP) continue
            synchronized(c) {
                TcpSender.onTimer(c, writer)
                val due = TcpSender.dueIn(c)
                if (due >= 0 && due < next) next = due
            }
        }
        return maxOf(next, 1)
    }

    /**
     * Closes idle sessions (UDP sockets are otherwise kept until the tunnel stops: one per DNS
     * query port) and forgets old ended ones. Run by the NIO thread about once a second.
     */
    fun sweep(now: Long = System.currentTimeMillis()) {
        manager.expireClosed(now, TIME_WAIT_MS)
        for (session in manager.connections()) {
            synchronized(session) {
                val idle = now - session.lastSeen
                val tcp = session.protocol == Protocol.TCP
                val limit = when {
                    !tcp -> if (session.destinationPort == 53) DNS_IDLE_MS else UDP_IDLE_MS
                    session.clientFin || session.serverFin -> CLOSING_IDLE_MS
                    else -> OPEN_IDLE_MS
                }
                if (idle < limit) return@synchronized
                val ip = session.lastIpHeader
                val th = session.lastTcpHeader
                if (tcp && !session.clientFin && ip != null && th != null) {
                    writer.write(TCPPacketFactory.createRstTo(ip, th, session.sendNext, session.recSequence))
                }
                session.isAbortingConnection = true
                session.cancelKey()
                manager.closeConnection(session)
            }
        }
    }

    /** Whether the network under the tunnel has IPv6; see ClumsyVpnService. */
    @Volatile
    var ipv6Upstream = false

    /** IPv6 goes out only when the network has it and the user has not asked for IPv4 only. */
    private val ipv6Allowed get() = ipv6Upstream && !dev.clumsydroid.impair.Impairer.effective.ipv4Only

    private val pingThreadPool: ExecutorService = ThreadPoolExecutor(
        1, 20, 60L, TimeUnit.SECONDS, SynchronousQueue(), ThreadPoolExecutor.DiscardPolicy()
    )

    @Throws(IOException::class)
    fun handlePacket(stream: ByteBuffer) {
        stream.rewind()
        // Malformed packets, IPv6 fragments and IPsec return null and are dropped.
        val ipHeader = IPPacketFactory.createIPHeader(stream) ?: return
        if (ipHeader.isFragment) return
        if (ipHeader.isV6 && !ipv6Allowed && !isDnsOverIpv6(stream, ipHeader)) return
        when (ipHeader.protocol) {
            6 -> handleTCPPacket(stream, ipHeader)
            17 -> handleUDPPacket(stream, ipHeader)
            1 -> if (!ipHeader.isV6) handleICMPPacket(stream, ipHeader)
            58 -> if (ipHeader.isV6) handleICMPv6Packet(stream, ipHeader)
            else -> Log.w(TAG, "Unsupported IP protocol: " + ipHeader.protocol)
        }
    }

    /**
     * With IPv4 only on a network that has IPv6, the tunnel's DNS servers may be IPv6 ones: their
     * queries still go through (and AAAA is answered empty), or every lookup would stall.
     */
    private fun isDnsOverIpv6(stream: ByteBuffer, ip: IPHeader): Boolean =
        ipv6Upstream && ip.protocol == 17 && stream.remaining() >= 8 &&
            (stream.getShort(stream.position() + 2).toInt() and 0xFFFF) == 53

    // ---------------------------------------------------------------- UDP

    @Throws(IOException::class)
    private fun handleUDPPacket(clientPacketData: ByteBuffer, ipHeader: IPHeader) {
        val udpHeader = UDPPacketFactory.createUDPHeader(clientPacketData)
        if (!ipv6Allowed && udpHeader.destinationPort == 53 && answerAaaaEmpty(clientPacketData, ipHeader, udpHeader)) {
            return
        }
        var connection = manager.getConnection(
            Protocol.UDP, ipHeader.destination, udpHeader.destinationPort,
            ipHeader.source, udpHeader.sourcePort
        )
        val newSession = connection == null
        if (connection == null) {
            connection = manager.createUDPConnection(
                ipHeader.destination, udpHeader.destinationPort,
                ipHeader.source, udpHeader.sourcePort
            )
        }
        synchronized(connection) {
            connection.lastIpHeader = ipHeader
            connection.lastUdpHeader = udpHeader
            manager.addClientData(clientPacketData, connection)
            connection.isDataForSendingReady = true
            if (newSession) nioService.registerSession(connection)
            connection.subscribeKey(SelectionKey.OP_WRITE)
            nioService.refreshSelect(connection)
        }
        manager.keepSessionAlive(connection)
    }

    /**
     * Answers a plain DNS query for AAAA records with an empty NOERROR reply, so apps never
     * try IPv6 addresses. Only when the network has no IPv6 (IPv6 is then dropped).
     */
    private fun answerAaaaEmpty(payload: ByteBuffer, ip: IPHeader, udp: UDPHeader): Boolean {
        val start = payload.position()
        val len = payload.limit() - start
        if (len < 17) return false
        val b = ByteArray(len)
        payload.get(b)
        payload.position(start)
        val flags = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        val qdCount = ((b[4].toInt() and 0xFF) shl 8) or (b[5].toInt() and 0xFF)
        if (flags and 0x8000 != 0 || qdCount != 1) return false
        var i = 12
        while (i < len && b[i].toInt() != 0) {
            val l = b[i].toInt() and 0xFF
            if (l and 0xC0 != 0) return false
            i += l + 1
        }
        i++ // terminating zero
        if (i + 4 > len) return false
        val qType = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
        if (qType != 28) return false
        val reply = b.copyOf(i + 4) // header + question only
        reply[2] = (0x80 or (b[2].toInt() and 0x79)).toByte() // QR=1, keep opcode and RD
        reply[3] = 0x80.toByte() // RA=1, RCODE=0
        for (k in 6..11) reply[k] = 0 // AN/NS/AR count = 0
        writer.write(UDPPacketFactory.createResponsePacket(ip, udp, reply))
        return true
    }

    // ---------------------------------------------------------------- TCP

    @Throws(IOException::class)
    private fun handleTCPPacket(clientPacketData: ByteBuffer, ip4Header: IPHeader) {
        val tcpHeader = TCPPacketFactory.createTCPHeader(clientPacketData)
        val dataLength = clientPacketData.limit() - clientPacketData.position()
        val sourceIP = ip4Header.source
        val destinationIP = ip4Header.destination
        val sourcePort = tcpHeader.getSourcePort()
        val destinationPort = tcpHeader.getDestinationPort()

        if (tcpHeader.isRST()) {
            resetTCPConnection(ip4Header, tcpHeader)
            return
        }
        if (tcpHeader.isSYN()) {
            replySynAck(ip4Header, tcpHeader)
            return
        }
        if (!tcpHeader.isACK()) {
            if (tcpHeader.isFIN()) {
                val connection = manager.getConnection(
                    Protocol.TCP, destinationIP, destinationPort, sourceIP, sourcePort
                )
                if (connection == null) ackFinAck(ip4Header, tcpHeader, null)
                else manager.keepSessionAlive(connection)
            }
            return
        }

        val key = getConnectionKey(Protocol.TCP, destinationIP, destinationPort, sourceIP, sourcePort)
        val connection = manager.getConnectionByKey(key)
        if (connection == null) {
            if (tcpHeader.isFIN()) sendLastAck(ip4Header, tcpHeader)
            else if (!manager.wasClosedRecently(key)) sendRstPacket(ip4Header, tcpHeader, dataLength)
            return
        }

        synchronized(connection) {
            connection.lastIpHeader = ip4Header
            connection.lastTcpHeader = tcpHeader

            // The acknowledgement and window first: every segment carries them, in order or not.
            val wasFull = connection.bufferedCount() >= TcpSender.MAX_BUFFER
            TcpSender.onAck(connection, tcpHeader.ackNumber, tcpHeader.windowSize, dataLength > 0, writer)
            // Room again for upstream reads: the selector must see the new interest.
            if (wasFull && connection.bufferedCount() < TcpSender.MAX_BUFFER && connection.selectionKey != null) {
                nioService.refreshSelect(connection)
            }
            connection.afterClientData()

            val diff = seqDiff(tcpHeader.sequenceNumber, connection.recSequence)
            if (diff > 0) {
                // A segment before this one is missing (dropped / reordered on purpose).
                // Discard it and repeat the last ACK, so the client retransmits.
                resendAck(connection)
                manager.keepSessionAlive(connection)
                return
            }

            if (dataLength > 0) {
                initConnect(destinationIP, destinationPort, connection)
                val overlap = -diff
                if (overlap >= dataLength) {
                    // Entirely old data (duplicate or retransmission): just re-ACK.
                    resendAck(connection)
                } else {
                    clientPacketData.position(clientPacketData.position() + overlap)
                    val added = manager.addClientData(clientPacketData, connection)
                    sendAck(ip4Header, tcpHeader, added, connection)
                }
            } else {
                if (connection.isClosingConnection) {
                    sendFinAck(ip4Header, tcpHeader, connection)
                } else if (connection.isAckedToFin && !tcpHeader.isFIN()) {
                    manager.closeConnection(Protocol.TCP, destinationIP, destinationPort, sourceIP, sourcePort)
                }
            }

            if (tcpHeader.isPSH()) {
                pushDataToDestination(connection, tcpHeader)
            }
            if (tcpHeader.isFIN()) {
                val inOrder = seqDiff(tcpHeader.sequenceNumber + dataLength, connection.recSequence) == 0
                when {
                    // Its FIN again (our ACK was lost or is late): ACK it again.
                    connection.clientFin -> resendAck(connection)
                    // Data before it is missing: the ACK above asks for that first.
                    !inOrder -> {}
                    // Nothing was ever sent upstream, so there is no connection to half-close.
                    !connection.isInitConnect -> ackFinAck(ip4Header, tcpHeader, connection)
                    else -> {
                        // Half-close: ACK the FIN, shut down upstream sending once the app's data
                        // is written, and keep carrying the server's answer.
                        connection.recSequence += 1
                        connection.clientFin = true
                        resendAck(connection)
                        if (connection.hasDataToSend()) pushDataToDestination(connection, tcpHeader)
                        connection.afterClientData()
                    }
                }
            }
            if (!connection.isAbortingConnection) manager.keepSessionAlive(connection)
        }
    }

    private fun initConnect(destinationIP: InetAddress, destinationPort: Int, connection: Connection) {
        if (connection.isInitConnect) return
        connection.isInitConnect = true
        try {
            val channel = connection.channel as SocketChannel
            connection.isConnected =
                channel.connect(InetSocketAddress(destinationIP, destinationPort))
            nioService.registerSession(connection)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to connect to ${destinationIP.hostAddress}:$destinationPort", e)
        }
    }

    private fun sendRstPacket(ip: IPHeader, tcp: TCPHeader, dataLength: Int) {
        writer.write(TCPPacketFactory.createRstData(ip, tcp, dataLength))
    }

    private fun sendLastAck(ip: IPHeader, tcp: TCPHeader) {
        writer.write(TCPPacketFactory.createResponseAckData(ip, tcp, tcp.sequenceNumber + 1))
    }

    private fun ackFinAck(ip: IPHeader, tcp: TCPHeader, connection: Connection?) {
        val data = TCPPacketFactory.createFinAckData(
            ip, tcp, tcp.sequenceNumber + 1, tcp.ackNumber, isFin = true, isAck = true
        )
        writer.write(data)
        if (connection != null) {
            connection.cancelKey()
            manager.closeConnection(connection)
        }
    }

    private fun sendFinAck(ip: IPHeader, tcp: TCPHeader, connection: Connection) {
        val seq = tcp.ackNumber
        writer.write(
            TCPPacketFactory.createFinAckData(ip, tcp, tcp.sequenceNumber, seq, isFin = true, isAck = false)
        )
        connection.sendNext = seq + 1
        connection.isClosingConnection = false
    }

    private fun pushDataToDestination(connection: Connection, tcp: TCPHeader) {
        connection.isDataForSendingReady = true
        connection.timestampReplyTo = tcp.timeStampSender
        connection.timestampSender = System.currentTimeMillis().toInt()
        connection.subscribeKey(SelectionKey.OP_WRITE)
        nioService.refreshSelect(connection)
    }

    private fun sendAck(ipHeader: IPHeader, tcpHeader: TCPHeader, accepted: Int, connection: Connection) {
        val ackNumber = connection.recSequence + accepted
        connection.recSequence = ackNumber
        writer.write(TCPPacketFactory.createResponseAckData(ipHeader, tcpHeader, ackNumber))
    }

    private fun resendAck(connection: Connection) {
        writer.write(
            TCPPacketFactory.createResponseAckData(
                connection.lastIpHeader!!, connection.lastTcpHeader!!, connection.recSequence
            )
        )
    }

    /**
     * Every session at once: TCP clients get an RST at the sequence they expect next (sent
     * through the inbound pipeline, so after any data still queued there), the upstream sockets
     * are aborted, and UDP sockets are closed so the next datagram leaves from a new port.
     */
    fun resetAll() {
        for (session in manager.connections()) {
            synchronized(session) {
                val ip = session.lastIpHeader
                val tcp = session.lastTcpHeader
                if (session.protocol == Protocol.TCP && ip != null && tcp != null) {
                    writer.write(TCPPacketFactory.createRstTo(ip, tcp, session.sendNext, session.recSequence))
                }
                session.isAbortingConnection = true
                session.cancelKey()
                try {
                    (session.channel as? SocketChannel)?.socket()?.setSoLinger(true, 0)
                } catch (_: Exception) {
                }
                manager.closeConnection(session)
            }
        }
    }

    /** Client sent RST: drop the session and reset the upstream socket as well. */
    private fun resetTCPConnection(ip: IPHeader, tcp: TCPHeader) {
        val session = manager.getConnection(
            Protocol.TCP, ip.destination, tcp.getDestinationPort(), ip.source, tcp.getSourcePort()
        ) ?: return
        synchronized(session) {
            session.isAbortingConnection = true
            session.cancelKey()
            try {
                (session.channel as? SocketChannel)?.socket()?.setSoLinger(true, 0)
            } catch (_: Exception) {
            }
            manager.closeConnection(session)
        }
    }

    @Throws(IOException::class)
    private fun replySynAck(ipHeader: IPHeader, tcpHeader: TCPHeader) {
        ipHeader.identification = 0
        val packet = TCPPacketFactory.createSynAckPacketData(ipHeader, tcpHeader)
        val tcpTransport = packet.transportHeader as TCPHeader
        val connection = manager.createTCPConnection(
            ipHeader.destination, tcpHeader.getDestinationPort(),
            ipHeader.source, tcpHeader.getSourcePort()
        )
        if (connection.lastIpHeader != null) {
            // Retransmitted or duplicated SYN for a session we already know.
            resendAck(connection)
            return
        }
        synchronized(connection) {
            // Segments to the client: its MSS (RFC 9293 defaults when it sent none), at most what
            // fits the tunnel's MTU.
            val ownMss = TunThread.MTU - ipHeader.getIPHeaderLength() - 20
            val clientMss = tcpHeader.mssOption().takeIf { it > 0 } ?: if (ipHeader.isV6) 1220 else 536
            connection.maxSegmentSize = minOf(clientMss, ownMss)
            connection.sendUnAck = tcpTransport.sequenceNumber
            connection.sendNext = tcpTransport.sequenceNumber + 1
            connection.recSequence = tcpTransport.ackNumber
            // The window in a SYN is never scaled; later ones by the shift it offered (we only
            // agree to scaling when it does).
            connection.clientWs = tcpHeader.windowScaleOption().coerceAtLeast(0)
            connection.clientWnd = tcpHeader.windowSize.toLong()
            connection.lastIpHeader = ipHeader
            connection.lastTcpHeader = tcpHeader
            writer.write(packet.buffer)
        }
    }

    // ---------------------------------------------------------------- ICMP

    private fun handleICMPPacket(clientPacketData: ByteBuffer, ipHeader: IPHeader) {
        val requestPacket = ICMPPacketFactory.parseICMPPacket(clientPacketData)
        if (requestPacket.type != ICMPPacket.ECHO_REQUEST_TYPE) return
        pingThreadPool.execute {
            try {
                if (!ipHeader.destination.isReachable(10000)) return@execute
                val response = ICMPPacketFactory.buildSuccessPacket(requestPacket)
                ipHeader.flip()
                writer.write(ICMPPacketFactory.packetToBuffer(ipHeader, response))
            } catch (e: Exception) {
                Log.w(TAG, "ICMP failed: " + e.message)
            }
        }
    }

    /** ICMPv6 echo request: answered with an echo reply when the destination answers one. */
    private fun handleICMPv6Packet(clientPacketData: ByteBuffer, ipHeader: IPHeader) {
        val start = clientPacketData.position()
        val len = clientPacketData.limit() - start
        if (len < 8 || clientPacketData.get(start).toInt() and 0xFF != 128) return
        val request = ByteArray(len).also { clientPacketData.get(it) }
        pingThreadPool.execute {
            try {
                if (!ipHeader.destination.isReachable(10000)) return@execute
                writer.write(echoReplyV6(ipHeader, request))
            } catch (e: Exception) {
                Log.w(TAG, "ICMPv6 failed: " + e.message)
            }
        }
    }

    fun shutdown() {
        pingThreadPool.shutdownNow()
    }
}
