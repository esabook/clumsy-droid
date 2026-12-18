package dev.clumsydroid.impair

/** Minimal read/write view over a raw IPv4 or IPv6 packet, enough for the impairment functions. */
class PacketInfo private constructor(
    val ipHeaderLen: Int,
    val totalLen: Int,
    val protocol: Int,
    val payloadOffset: Int,
    val isV6: Boolean,
) {
    val isTcp get() = protocol == PROTO_TCP
    val isUdp get() = protocol == PROTO_UDP
    val isIcmp get() = protocol == PROTO_ICMP || protocol == PROTO_ICMPV6
    val payloadLen get() = totalLen - payloadOffset

    /** Where the source address starts; the destination follows it. */
    val srcAt get() = if (isV6) 8 else 12
    val dstAt get() = if (isV6) 24 else 16
    val addrLen get() = if (isV6) 16 else 4

    companion object {
        const val PROTO_ICMP = 1
        const val PROTO_TCP = 6
        const val PROTO_UDP = 17
        const val PROTO_ICMPV6 = 58
        private const val TCP_FLAG_RST = 0x04

        fun parse(b: ByteArray): PacketInfo? {
            if (b.isEmpty()) return null
            val v6 = when ((b[0].toInt() shr 4) and 0xF) {
                4 -> false
                6 -> true
                else -> return null
            }
            var ihl: Int
            val total: Int
            var proto: Int
            if (v6) {
                if (b.size < 40) return null
                total = minOf(40 + u16(b, 4), b.size)
                proto = b[6].toInt() and 0xFF
                ihl = 40
                while (proto == 0 || proto == 43 || proto == 60) { // hop-by-hop, routing, destination options
                    if (ihl + 8 > total) return null
                    proto = b[ihl].toInt() and 0xFF
                    ihl += ((b[ihl + 1].toInt() and 0xFF) + 1) * 8
                }
                if (ihl > total) return null
            } else {
                if (b.size < 20) return null
                ihl = (b[0].toInt() and 0xF) * 4
                total = minOf(u16(b, 2), b.size)
                if (ihl < 20 || total < ihl) return null
                proto = b[9].toInt() and 0xFF
            }
            val payload = when (proto) {
                PROTO_TCP -> if (total < ihl + 20) return null else ihl + ((b[ihl + 12].toInt() shr 4) and 0xF) * 4
                PROTO_UDP -> if (total < ihl + 8) return null else ihl + 8
                else -> total
            }
            return PacketInfo(ihl, total, proto, minOf(payload, total), v6)
        }

        private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

        private val TAMPER_PATTERNS = byteArrayOf(0x64, 0x13, 0x88.toByte(), 0x40, 0x1F, 0xA0.toByte(), 0xAA.toByte(), 0x55)

        /**
         * Same bytes and pattern as clumsy's tamper.c: all of a short payload, else the middle quarter.
         * [pattern] is where in the pattern to start; returns where the next packet continues. The
         * caller keeps it, so each pipeline (and a seeded rerun) tampers the same way every time.
         */
        fun tamper(b: ByteArray, info: PacketInfo, pattern: Int): Int {
            val off = info.payloadOffset
            val len = info.payloadLen
            if (len <= 0) return pattern
            val (start, count) = if (len <= 4) off to len else {
                val q = len / 4
                (off + len / 2 - q / 2 + 1) to q
            }
            var ix = pattern
            for (i in start until start + count) {
                b[i] = (b[i].toInt() xor TAMPER_PATTERNS[ix++ and 7].toInt()).toByte()
            }
            return ix
        }

        fun setRst(b: ByteArray, info: PacketInfo) {
            val i = info.ipHeaderLen + 13
            b[i] = (b[i].toInt() or TCP_FLAG_RST).toByte()
        }

        /** Recomputes the TCP or UDP checksum (an IPv4 header checksum is unaffected). */
        fun fixTransportChecksum(b: ByteArray, info: PacketInfo) {
            val csumAt = when {
                info.isTcp -> info.ipHeaderLen + 16
                info.isUdp -> info.ipHeaderLen + 6
                else -> return
            }
            b[csumAt] = 0
            b[csumAt + 1] = 0
            val segLen = info.totalLen - info.ipHeaderLen
            var sum = 0L
            for (i in info.srcAt until info.dstAt + info.addrLen step 2) sum += u16(b, i) // both addresses
            sum += info.protocol
            sum += segLen
            var i = info.ipHeaderLen
            while (i + 1 < info.totalLen) {
                sum += u16(b, i); i += 2
            }
            if (i < info.totalLen) sum += (b[i].toInt() and 0xFF) shl 8
            while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
            var c = sum.inv().toInt() and 0xFFFF
            if (c == 0 && info.isUdp) c = 0xFFFF
            b[csumAt] = (c shr 8).toByte()
            b[csumAt + 1] = c.toByte()
        }
    }
}
