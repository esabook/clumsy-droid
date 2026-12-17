package dev.clumsydroid.vpn.util

import android.util.Log
import dev.clumsydroid.vpn.formatTag
import dev.clumsydroid.vpn.transport.protocol.TCPHeader
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Helper class to perform various useful task
 */
object PacketUtil {
    @get:Synchronized
    private var packetId = 0
    fun getPacketId() = packetId++

    val currentTime: Int
        get() = (System.currentTimeMillis() / 1000).toInt()

    /**
     * convert int to byte array
     * [...](https://docs.oracle.com/javase/tutorial/java/nutsandbolts/datatypes.html)
     *
     * @param value  int value 32 bits
     * @param buffer array of byte to write to
     * @param offset position to write to
     */
    fun writeIntToBytes(value: Int, buffer: ByteArray, offset: Int) {
        if (buffer.size - offset < 4) {
            return
        }
        buffer[offset] = (value ushr 24 and 0x000000FF).toByte()
        buffer[offset + 1] = (value shr 16 and 0x000000FF).toByte()
        buffer[offset + 2] = (value shr 8 and 0x000000FF).toByte()
        buffer[offset + 3] = (value and 0x000000FF).toByte()
    }

    /**
     * convert array of max 4 bytes to int
     *
     * @param buffer byte array
     * @param start  Starting point to be read in byte array
     * @param length Length to be read
     * @return value of int
     */
    fun getNetworkInt(buffer: ByteArray, start: Int, length: Int): Int {
        var value = 0
        var end = start + Math.min(length, 4)
        if (end > buffer.size) end = buffer.size
        for (i in start until end) {
            value = value or (buffer[i].toInt() and 0xFF)
            if (i < end - 1) value = value shl 8
        }
        return value
    }

    /**
     * validate IP Header checksum
     *
     * @param data byte stream
     * @return boolean
     */
    fun isValidIPChecksum(data: ByteArray, length: Int): Boolean {
        var start = 0
        var sum = 0
        while (start < length) {
            sum += getNetworkInt(data, start, 2)
            start = start + 2
        }

        //carry over one's complement
        while (sum shr 16 > 0) sum = (sum and 0xffff) + (sum shr 16)

        //flip the bit to get one' complement
        sum = sum.inv()
        val buffer = ByteBuffer.allocate(4)
        buffer.putInt(sum)
        return buffer.getShort(2).toInt() == 0
    }

    fun calculateChecksum(data: ByteArray, offset: Int, length: Int): ByteArray {
        var start = offset
        var sum = 0
        while (start < length) {
            sum += getNetworkInt(data, start, 2)
            start = start + 2
        }
        //carry over one's complement
        while (sum shr 16 > 0) {
            sum = (sum and 0xffff) + (sum shr 16)
        }
        //flip the bit to get one' complement
        sum = sum.inv()

        //extract the last two byte of int
        val checksum = ByteArray(2)
        checksum[0] = (sum shr 8).toByte()
        checksum[1] = sum.toByte()
        return checksum
    }

    /**
     * TCP, UDP or ICMPv6 checksum of [length] bytes at [offset] (checksum field zeroed), over the
     * IPv4 or IPv6 pseudo-header. Both sum to the same words: addresses, protocol, length.
     */
    fun transportChecksum(
        data: ByteArray, offset: Int, length: Int, source: ByteArray, destination: ByteArray, protocol: Int,
    ): ByteArray {
        var sum = 0L
        for (addr in arrayOf(source, destination)) {
            var i = 0
            while (i + 1 < addr.size) { sum += getNetworkInt(addr, i, 2); i += 2 }
        }
        sum += protocol
        sum += length
        var i = offset
        val end = offset + length
        while (i + 1 < end) { sum += getNetworkInt(data, i, 2); i += 2 }
        if (i < end) sum += (data[i].toInt() and 0xFF) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        var c = sum.inv().toInt() and 0xFFFF
        if (c == 0 && protocol == 17) c = 0xFFFF // UDP: 0 means "no checksum"
        return byteArrayOf((c shr 8).toByte(), c.toByte())
    }

    /**
     * detect packet corruption flag in tcp options sent from client ACK
     *
     * @param tcpHeader TCPHeader
     * @return boolean
     */
    fun isPacketCorrupted(tcpHeader: TCPHeader): Boolean {
        val options = tcpHeader.options
        if (options != null) {
            var i = 0
            while (i < options.size) {
                val kind = options[i]
                if (kind.toInt() == 0 || kind.toInt() == 1) {
                } else if (kind.toInt() == 2) {
                    i += 3
                } else if (kind.toInt() == 3 || kind.toInt() == 14) {
                    i += 2
                } else if (kind.toInt() == 4) {
                    i++
                } else if (kind.toInt() == 5 || kind.toInt() == 15) {
                    i = i + options[++i] - 2
                } else if (kind.toInt() == 8) {
                    i += 9
                } else if (kind.toInt() == 23) {
                    return true
                } else {
                    Log.e(
                        formatTag(PacketUtil::class.java.name),
                        "unknown option: $kind"
                    )
                }
                i++
            }
        }
        return false
    }
}

