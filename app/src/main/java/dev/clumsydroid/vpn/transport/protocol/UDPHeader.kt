package dev.clumsydroid.vpn.transport.protocol


import dev.clumsydroid.vpn.util.PacketUtil
import java.nio.ByteBuffer


/**
 * UDP报头的数据结构。
 */
data class UDPHeader(
    var sourcePort: Int = 0, //源端口号 16bit
    var destinationPort: Int = 0, //目的端口号 16bit
    var length: Int = 0, //UDP数据报长度 16bit
    var checksum: Int = 0 //校验和 16bit
)


object UDPPacketFactory {
    @JvmStatic
    fun createUDPHeader(stream: ByteBuffer): UDPHeader {
        require(stream.remaining() >= 8) { "Minimum UDP header is 8 bytes." }
        val srcPort = stream.getShort().toInt() and 0xffff
        val destPort = stream.getShort().toInt() and 0xffff
        val length = stream.getShort().toInt() and 0xffff
        val checksum = stream.getShort().toInt()
        return UDPHeader(srcPort, destPort, length, checksum)
    }

    /** A UDP datagram back to the VPN client: [packetData] from the destination of [ip]/[udp]. */
    @JvmStatic
    fun createResponsePacket(ip: IPHeader, udp: UDPHeader, packetData: ByteArray?): ByteArray {
        val udpLen = 8 + (packetData?.size ?: 0)
        val ipHeader = ip.copy()
        ipHeader.flip()
        ipHeader.setMayFragment(false)
        ipHeader.identification = PacketUtil.getPacketId()
        ipHeader.totalLength = ipHeader.getIPHeaderLength() + udpLen
        val ipData = ipHeader.toBytes()
        if (!ipHeader.isV6) {
            ipData[10] = 0
            ipData[11] = 0
            System.arraycopy(PacketUtil.calculateChecksum(ipData, 0, ipData.size), 0, ipData, 10, 2)
        }
        val buffer = ByteBuffer.allocate(ipHeader.totalLength)
        buffer.put(ipData)
        buffer.putShort(udp.destinationPort.toShort())
        buffer.putShort(udp.sourcePort.toShort())
        buffer.putShort(udpLen.toShort())
        buffer.putShort(0)
        packetData?.let { buffer.put(it) }
        val out = buffer.array()
        // mandatory for IPv6; optional for IPv4 but cheap
        val checksum = PacketUtil.transportChecksum(out, ipData.size, udpLen, ipHeader.sourceIP, ipHeader.destinationIP, 17)
        System.arraycopy(checksum, 0, out, ipData.size + 6, 2)
        return out
    }
}

