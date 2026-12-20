package dev.clumsydroid.vpn

import android.util.Log
import dev.clumsydroid.vpn.socket.CloseableConnection
import dev.clumsydroid.vpn.transport.protocol.IPHeader
import dev.clumsydroid.vpn.transport.protocol.TCPHeader
import dev.clumsydroid.vpn.transport.protocol.UDPHeader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.spi.AbstractSelectableChannel
import kotlin.concurrent.Volatile

class Connection(
    val protocol: Protocol,
    val sourceIp: InetAddress, val sourcePort: Int,
    val destinationIp: InetAddress, val destinationPort: Int,
    private val connectionCloser: CloseableConnection
) {

    var channel: AbstractSelectableChannel? = null
    var selectionKey: SelectionKey? = null

    /**
     * Data from the remote host not yet sent to the app: received[receivedStart until receivedEnd].
     * Taking a segment moves receivedStart, so cutting a read into MSS-sized segments copies each
     * byte once (the ByteArrayOutputStream this replaces copied the whole rest per segment).
     */
    private var received = ByteArray(0)
    private var receivedStart = 0
    private var receivedEnd = 0

    //发送缓冲区，用于存储要从vpn客户端发送到目标主机的数据
    private val sendingStream: ByteArrayOutputStream = ByteArrayOutputStream()

    var hasReceivedLastSegment = false

    /**
     * 是否初始化链接 针对代理判断协议延迟初始化
     */
    var isInitConnect = false

    //指示三向握手是否已完成
    var isConnected = false

    //从客户端接收的最后一个数据包
    var lastIpHeader: IPHeader? = null
    var lastTcpHeader: TCPHeader? = null
    var lastUdpHeader: UDPHeader? = null

    var timestampSender = 0
    var timestampReplyTo = 0

    //从客户端接收的序列
    var recSequence: Long = 0

    //在tcp选项内的SYN期间由客户端发送
    var maxSegmentSize = 0

    //跟踪我们发送给客户端的ack，并等待客户端返回ack
    var sendUnAck: Long = 0

    //发送到客户端的下一个ack
    var sendNext: Long = 0

    //true when connection is about to be close
    var isClosingConnection = false

    //指示客户端的数据已准备好发送到目标
    @Volatile
    var isDataForSendingReady = false

    //closing session and aborting connection, will be done by background task
    @Volatile
    var isAbortingConnection = false

    //indicate that vpn client has sent FIN flag and it has been acked
    var isAckedToFin = false

    /** Last traffic either way (ms); idle sessions are closed by ConnectionHandler.sweep. */
    @Volatile
    var lastSeen = System.currentTimeMillis()

    /** The app sent its FIN and we acknowledged it: upstream gets a shutdown once written. */
    var clientFin = false

    /** The server closed its side and the app got our FIN. */
    var serverFin = false

    private var upShut = false

    /**
     * After the app's FIN: shuts the upstream socket's sending side once everything the app
     * sent is written (half-close), and ends the session when the server has closed too.
     * Call with the session locked.
     */
    fun afterClientData() {
        if (!clientFin || hasDataToSend()) return
        val ch = channel as? java.nio.channels.SocketChannel
        if (!upShut && ch != null && ch.isConnected) {
            upShut = true
            try {
                ch.shutdownOutput()
            } catch (e: IOException) {
                Log.w("Connection", "shutdownOutput $this", e)
            }
        }
        if (serverFin) {
            cancelKey()
            closeConnection()
        }
    }

    companion object {
        fun getConnectionKey(
            protocol: Protocol, destIp: InetAddress, destPort: Int, sourceIp: InetAddress, sourcePort: Int
        ): String {
            return protocol.name + "|" + sourceIp.hostAddress + ":" + sourcePort +
                    "->" + destIp.hostAddress + ":" + destPort
        }
    }

//    fun getConnectionKey(): String {
//        return getConnectionKey(protocol, destinationIp, destinationIp, sourceIp, sourcePort)
//    }

    fun closeConnection() {
        connectionCloser.closeConnection(this)
    }

    /**
     * 设置要发送到目标服务器的数据
     */
    @Synchronized
    fun setSendingData(data: ByteBuffer): Int {
        val remaining = data.remaining()
        sendingStream.write(data.array(), data.position(), data.remaining())
        return remaining
    }

    @Synchronized
    fun addReceivedData(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        if (length <= 0) return
        val pending = receivedEnd - receivedStart
        if (receivedEnd + length > received.size) {
            // Move what is pending to the front, growing only if that is not enough.
            val target = if (pending + length > received.size) ByteArray(maxOf(received.size * 2, pending + length)) else received
            System.arraycopy(received, receivedStart, target, 0, pending)
            received = target
            receivedStart = 0
            receivedEnd = pending
        }
        System.arraycopy(data, offset, received, receivedEnd, length)
        receivedEnd += length
    }

    /** Takes up to [maxSize] bytes of received data, oldest first; empty when there is none. */
    @Synchronized
    fun getReceivedData(maxSize: Int): ByteArray {
        val n = minOf(maxSize, receivedEnd - receivedStart)
        val data = received.copyOfRange(receivedStart, receivedStart + n)
        receivedStart += n
        if (receivedStart == receivedEnd) {
            receivedStart = 0
            receivedEnd = 0
        }
        return data
    }

    /**
     * buffer has more data for vpn client
     */
    @Synchronized
    fun hasReceivedData(): Boolean = receivedEnd > receivedStart

    fun hasDataToSend(): Boolean {
        return sendingStream.size() > 0
    }

    /**
     * 出列数据以发送到服务器
     */
    @Synchronized
    fun getSendingData(): ByteArray? {
        val data = sendingStream.toByteArray()
        sendingStream.reset()
        return data
    }

    fun cancelKey() {
        selectionKey?.let {
            synchronized(it) {
                if (!it.isValid) return
                it.cancel()
            }
        }

    }

    fun subscribeKey(op: Int) {
        selectionKey?.let {
            synchronized(it) {
                if (!it.isValid) return
                it.interestOps(it.interestOps() or op)
            }
        }
    }

    fun unsubscribeKey(op: Int) {
        selectionKey?.let {
            synchronized(it) {
                if (!it.isValid) return
                it.interestOps(it.interestOps() and op.inv())
            }
        }
    }

    override fun toString(): String {
       return "Connection{" +
                    "protocol=" + protocol +
                    ", sourceIp=" + sourceIp.hostAddress +
                    ", sourcePort=" + sourcePort +
                    ", destinationIp=" + destinationIp.hostAddress +
                    ", destinationPort=" + destinationPort +
                    '}'
    }

}