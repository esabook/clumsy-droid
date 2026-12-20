package dev.clumsydroid.vpn.transport.protocol

import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * An IPv4 or IPv6 header (ProxyPin's IPHeader, extended to IPv6 for clumsy-droid).
 *
 * Addresses are raw bytes: 4 for IPv4, 16 for IPv6. [protocol] is the transport protocol: for
 * IPv6 the next header after any hop-by-hop, routing or destination options headers, which
 * [toBytes] leaves out. [totalLength] is the whole packet, header included, for both versions.
 */
class IPHeader(
    val ipVersion: Int,
    private var internetHeaderLength: Int, // IPv4 only, in 32-bit words
    private var typeOfService: Int,        // IPv4 TOS byte, IPv6 traffic class
    var totalLength: Int,
    var identification: Int,               // IPv4 only
    private var flags: Int,                // IPv4 only: 0x40 don't fragment, 0x20 more fragments
    var fragmentOffset: Int,               // IPv4 only
    var timeToLive: Int,                   // IPv6 hop limit
    var protocol: Int,
    var headerChecksum: Int,
    var sourceIP: ByteArray,
    var destinationIP: ByteArray,
    private var flowLabel: Int = 0,        // IPv6 only
) {
    /** An IPv4 fragment: only the first has the ports, and nothing here reassembles them. */
    val isFragment: Boolean get() = ipVersion == 4 && (fragmentOffset != 0 || flags and 0x20 != 0)

    val isV6 get() = ipVersion == 6

    val source: InetAddress get() = InetAddress.getByAddress(sourceIP)
    val destination: InetAddress get() = InetAddress.getByAddress(destinationIP)

    fun setMayFragment(mayFragment: Boolean) {
        flags = if (mayFragment) flags or 0x40 else flags and 0x40.inv()
    }

    /** The length [toBytes] writes. */
    fun getIPHeaderLength(): Int = if (isV6) IPV6_HEADER_SIZE else internetHeaderLength * 4

    fun copy(): IPHeader = IPHeader(
        ipVersion, internetHeaderLength, typeOfService, totalLength, identification, flags,
        fragmentOffset, timeToLive, protocol, headerChecksum, sourceIP.copyOf(), destinationIP.copyOf(), flowLabel,
    )

    /** Swaps source and destination. */
    fun flip() {
        val s = sourceIP
        sourceIP = destinationIP
        destinationIP = s
    }

    /** The header; for IPv4 the checksum field is [headerChecksum], callers recompute it. */
    fun toBytes(): ByteArray {
        val buffer = ByteBuffer.allocate(getIPHeaderLength()).order(ByteOrder.BIG_ENDIAN)
        if (isV6) {
            buffer.putInt((6 shl 28) or ((typeOfService and 0xFF) shl 20) or (flowLabel and 0xFFFFF))
            buffer.putShort((totalLength - IPV6_HEADER_SIZE).toShort())
            buffer.put(protocol.toByte())
            buffer.put(timeToLive.toByte())
            buffer.put(sourceIP)
            buffer.put(destinationIP)
        } else {
            buffer.put(((4 shl 4) or internetHeaderLength).toByte())
            buffer.put(typeOfService.toByte())
            buffer.putShort(totalLength.toShort())
            buffer.putShort(identification.toShort())
            buffer.put(((fragmentOffset shr 8) and 0x1F or flags).toByte())
            buffer.put(fragmentOffset.toByte())
            buffer.put(timeToLive.toByte())
            buffer.put(protocol.toByte())
            buffer.putShort(headerChecksum.toShort())
            buffer.put(sourceIP)
            buffer.put(destinationIP) // options, if any, are left as zeros (end of options)
        }
        return buffer.array()
    }

    companion object {
        const val IPV6_HEADER_SIZE = 40
    }
}

object IPPacketFactory {
    private const val IP4_HEADER_SIZE = 20

    /** IPv6 extension headers that are skipped to reach the transport header. */
    private val SKIPPED_V6 = setOf(0, 43, 60) // hop-by-hop, routing, destination options

    /**
     * Reads the IP header at the buffer's position and leaves it at the transport header.
     * Null for anything else: other versions, IPv6 fragments, IPsec.
     */
    fun createIPHeader(buffer: ByteBuffer): IPHeader? {
        if (buffer.remaining() < IP4_HEADER_SIZE) return null
        val first = buffer.get().toInt() and 0xFF
        return when (first shr 4) {
            4 -> v4(buffer, first and 0x0F)
            6 -> v6(buffer, first)
            else -> null
        }
    }

    private fun v4(buffer: ByteBuffer, ihl: Int): IPHeader? {
        if (ihl < 5 || buffer.remaining() < ihl * 4 - 1) return null
        val tos = buffer.get().toInt() and 0xFF
        val totalLength = buffer.getShort().toInt() and 0xFFFF
        val identification = buffer.getShort().toInt() and 0xFFFF
        val flagsAndOffset = buffer.getShort().toInt() and 0xFFFF
        val ttl = buffer.get().toInt() and 0xFF
        val protocol = buffer.get().toInt() and 0xFF
        val checksum = buffer.getShort().toInt() and 0xFFFF
        val src = ByteArray(4).also { buffer.get(it) }
        val dst = ByteArray(4).also { buffer.get(it) }
        buffer.position(buffer.position() + (ihl - 5) * 4) // options are dropped
        return IPHeader(
            4, ihl, tos, totalLength, identification, (flagsAndOffset shr 8) and 0x60,
            flagsAndOffset and 0x1FFF, ttl, protocol, checksum, src, dst,
        )
    }

    private fun v6(buffer: ByteBuffer, first: Int): IPHeader? {
        if (buffer.remaining() < IPHeader.IPV6_HEADER_SIZE - 1) return null
        val rest = buffer.get().toInt() and 0xFF
        val flowLow = buffer.getShort().toInt() and 0xFFFF
        val trafficClass = ((first and 0x0F) shl 4) or (rest shr 4)
        val flowLabel = ((rest and 0x0F) shl 16) or flowLow
        val payloadLength = buffer.getShort().toInt() and 0xFFFF
        var next = buffer.get().toInt() and 0xFF
        val hopLimit = buffer.get().toInt() and 0xFF
        val src = ByteArray(16).also { buffer.get(it) }
        val dst = ByteArray(16).also { buffer.get(it) }
        while (next in SKIPPED_V6) {
            if (buffer.remaining() < 8) return null
            val start = buffer.position()
            next = buffer.get().toInt() and 0xFF
            val len = ((buffer.get().toInt() and 0xFF) + 1) * 8
            if (buffer.remaining() < len - 2) return null
            buffer.position(start + len)
        }
        if (next == 44 || next == 50 || next == 51) return null // fragment, ESP, AH
        return IPHeader(
            6, 0, trafficClass, IPHeader.IPV6_HEADER_SIZE + payloadLength, 0, 0, 0,
            hopLimit, next, 0, src, dst, flowLabel,
        )
    }
}
