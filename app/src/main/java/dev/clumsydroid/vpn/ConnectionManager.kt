/*
 * Derived from ProxyPin (https://github.com/wanghongenpin/proxypin), Apache-2.0.
 * Changes: removed proxy redirection, process lookup and network-change handling;
 * every connection goes directly to its real destination.
 */
package dev.clumsydroid.vpn

import android.util.Log
import dev.clumsydroid.vpn.socket.CloseableConnection
import dev.clumsydroid.vpn.socket.Constant
import dev.clumsydroid.vpn.socket.ProtectSocketHolder.Companion.protect
import dev.clumsydroid.vpn.util.PacketUtil
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap

/** Tracks the userspace TCP/UDP sessions of VPN clients. */
class ConnectionManager private constructor() : CloseableConnection {
    companion object {
        private const val TAG = "ConnectionManager"
        val instance = ConnectionManager()
    }

    private val table: ConcurrentMap<String, Connection> = ConcurrentHashMap()

    /**
     * TCP sessions that ended, by key, with when (TIME-WAIT): their late segments (an ACK of our
     * FIN, a retransmission held back by lag) are ignored. An RST to them could make the app
     * throw away data it has received but not read yet.
     */
    private val closed: ConcurrentMap<String, Long> = ConcurrentHashMap()

    fun wasClosedRecently(key: String): Boolean = closed.containsKey(key)

    override fun closeConnection(connection: Connection) {
        closeConnection(
            connection.protocol, connection.destinationIp, connection.destinationPort,
            connection.sourceIp, connection.sourcePort
        )
    }

    fun closeConnection(protocol: Protocol, ip: InetAddress, port: Int, srcIp: InetAddress, srcPort: Int) {
        val key = Connection.getConnectionKey(protocol, ip, port, srcIp, srcPort)
        val connection = table.remove(key) ?: return
        if (protocol == Protocol.TCP) closed[key] = System.currentTimeMillis()
        try {
            connection.channel?.close()
        } catch (e: IOException) {
            Log.w(TAG, "close $key", e)
        }
    }

    /** Forgets ended sessions older than [timeWaitMs]. */
    fun expireClosed(now: Long, timeWaitMs: Long) {
        closed.entries.removeIf { now - it.value >= timeWaitMs }
    }

    fun getConnection(protocol: Protocol, ip: InetAddress, port: Int, srcIp: InetAddress, srcPort: Int): Connection? =
        getConnectionByKey(Connection.getConnectionKey(protocol, ip, port, srcIp, srcPort))

    fun getConnectionByKey(key: String?): Connection? = table[key]

    /** Creates the session; the socket connects lazily on the first data segment. */
    fun createTCPConnection(ip: InetAddress, port: Int, srcIp: InetAddress, srcPort: Int): Connection {
        val key = Connection.getConnectionKey(Protocol.TCP, ip, port, srcIp, srcPort)
        table[key]?.let { return it }

        val connection = Connection(Protocol.TCP, srcIp, srcPort, ip, port, this)
        val channel = SocketChannel.open()
        channel.socket().keepAlive = true
        channel.socket().tcpNoDelay = true
        channel.socket().soTimeout = 0
        channel.socket().receiveBufferSize = Constant.MAX_RECEIVE_BUFFER_SIZE
        channel.configureBlocking(false)
        protect(channel.socket())
        connection.channel = channel
        table[key] = connection
        return connection
    }

    @Throws(IOException::class)
    fun createUDPConnection(ip: InetAddress, port: Int, srcIp: InetAddress, srcPort: Int): Connection {
        val key = Connection.getConnectionKey(Protocol.UDP, ip, port, srcIp, srcPort)
        table[key]?.let { return it }

        val connection = Connection(Protocol.UDP, srcIp, srcPort, ip, port, this)
        val channel = DatagramChannel.open()
        channel.socket().soTimeout = 0
        channel.configureBlocking(false)
        protect(channel.socket())
        connection.channel = channel
        channel.connect(InetSocketAddress(ip, port))
        connection.isConnected = channel.isConnected
        table[key] = connection
        return connection
    }

    /** Queues client data; it is sent to the destination on PSH (TCP) or right away (UDP). */
    fun addClientData(buffer: ByteBuffer, session: Connection): Int =
        if (buffer.limit() <= buffer.position()) 0 else session.setSendingData(buffer)

    fun connections(): List<Connection> = ArrayList(table.values)

    fun closeAll() {
        closed.clear()
        for (key in ArrayList(table.keys)) {
            val connection = table.remove(key) ?: continue
            connection.isAbortingConnection = true
            connection.cancelKey()
            try {
                connection.channel?.close()
            } catch (_: IOException) {
            }
        }
    }

    /**
     * Notes traffic on a live session. It used to put the session back in the table as well,
     * which brought back one that had just ended (closed socket and all).
     */
    fun keepSessionAlive(connection: Connection) {
        connection.lastSeen = System.currentTimeMillis()
    }
}
