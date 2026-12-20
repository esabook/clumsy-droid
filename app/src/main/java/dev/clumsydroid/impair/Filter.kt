package dev.clumsydroid.impair

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Which packets the functions apply to, a small cousin of clumsy's WinDivert filter. The target
 * app already narrows traffic down to one app; this narrows it to one server, port or protocol.
 * Packets that do not match pass untouched. Always about the *remote* end: the destination of
 * outbound packets, the source of inbound ones.
 *
 *   tcp | udp | icmp           protocol (icmp covers ICMPv6); `tcp 443` and `udp 7000-7100` add a port
 *   port 443 | port 7000-7100  remote port (a bare number or range means the same)
 *   ip 203.0.113.7 | ip 10.0.0.0/8   remote address or CIDR, IPv4 or IPv6 (bare ones work too)
 *   host example.com           that host and its subdomains, learned from DNS answers and TLS SNI
 *   not | and | or | ( )       also ! && ||; terms side by side mean and
 *
 * Examples: `udp port 7777`, `host api.example.com`, `tcp 443 and not host cdn.example.com`.
 */
sealed interface Filter {
    fun matches(p: Packet): Boolean

    /** The remote end of one packet: 4 or 16 address bytes. port is -1 for protocols without ports. */
    class Packet(val protocol: Int, val ip: ByteArray, val port: Int)

    class Proto(private val proto: Int) : Filter {
        override fun matches(p: Packet) = p.protocol == proto ||
            (proto == PacketInfo.PROTO_ICMP && p.protocol == PacketInfo.PROTO_ICMPV6)
    }

    class Port(private val from: Int, private val to: Int) : Filter {
        override fun matches(p: Packet) = p.port in from..to
    }

    /** [net] is 4 or 16 bytes; only addresses of the same family match. */
    class Cidr(private val net: ByteArray, private val bits: Int) : Filter {
        override fun matches(p: Packet): Boolean {
            if (p.ip.size != net.size) return false
            var left = bits
            var i = 0
            while (left > 0) {
                val mask = if (left >= 8) 0xFF else (0xFF shl (8 - left)) and 0xFF
                if ((p.ip[i].toInt() xor net[i].toInt()) and mask != 0) return false
                left -= 8; i++
            }
            return true
        }
    }

    class Host(private val name: String) : Filter {
        override fun matches(p: Packet) = Hosts.namesOf(p.ip).any { it == name || it.endsWith(".$name") }
    }

    class Not(private val f: Filter) : Filter {
        override fun matches(p: Packet) = !f.matches(p)
    }

    class And(private val a: Filter, private val b: Filter) : Filter {
        override fun matches(p: Packet) = a.matches(p) && b.matches(p)
    }

    class Or(private val a: Filter, private val b: Filter) : Filter {
        override fun matches(p: Packet) = a.matches(p) || b.matches(p)
    }

    class Error(message: String) : Exception(message)

    companion object {
        /** Parses [text]; throws [Error] with a short reason. Blank text is not a filter. */
        fun parse(text: String): Filter = Parser(tokens(text)).run()

        /** Null when [text] is blank or valid, else why it is not. */
        fun check(text: String): String? = if (text.isBlank()) null else try {
            parse(text); null
        } catch (e: Error) {
            e.message
        }

        /** One space between tokens, lower case: the form stored and shown. */
        fun normalize(text: String) = tokens(text).joinToString(" ").replace("( ", "(").replace(" )", ")")

        /** The remote end of an IP packet in [dir], or null if it is not one. */
        fun remoteOf(b: ByteArray, dir: Direction): Packet? {
            val info = PacketInfo.parse(b) ?: return null
            val ipAt = if (dir == Direction.OUTBOUND) info.dstAt else info.srcAt
            val ip = b.copyOfRange(ipAt, ipAt + info.addrLen)
            val hasPorts = (info.isTcp || info.isUdp) && b.size >= info.ipHeaderLen + 4
            val port = if (!hasPorts) -1 else u16(b, info.ipHeaderLen + if (dir == Direction.OUTBOUND) 2 else 0)
            return Packet(info.protocol, ip, port)
        }

        private fun tokens(text: String): List<String> =
            text.lowercase()
                .replace("(", " ( ").replace(")", " ) ")
                .replace("&&", " and ").replace("||", " or ").replace("!", " not ")
                .split(Regex("\\s+")).filter { it.isNotEmpty() }

        /**
         * toIntOrNull for ASCII digits only. The JVM's own goes through Character.digit, so
         * "٤٤٣" (Arabic-Indic) or "４４３" (fullwidth) would read as 443.
         */
        private fun String.asciiInt(radix: Int = 10): Int? = if (any { it.code > 0x7F }) null else toIntOrNull(radix)

        internal fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
        internal fun u32(b: ByteArray, i: Int) = (u16(b, i) shl 16) or u16(b, i + 2)

        internal fun ipv4(s: String): ByteArray? {
            val parts = s.split('.')
            if (parts.size != 4) return null
            val v = ByteArray(4)
            for ((i, p) in parts.withIndex()) {
                v[i] = (p.asciiInt()?.takeIf { it in 0..255 && p.length <= 3 } ?: return null).toByte()
            }
            return v
        }

        /** An IPv6 literal (`::` shorthand and a trailing dotted IPv4 allowed), without DNS. */
        internal fun ipv6(s: String): ByteArray? {
            if (!s.contains(':') || s.count { it == ':' } > 7 || s.indexOf("::") != s.lastIndexOf("::")) return null
            val halves = s.split("::")
            fun words(part: String): List<Int>? {
                if (part.isEmpty()) return emptyList()
                val out = mutableListOf<Int>()
                val groups = part.split(':')
                for ((i, g) in groups.withIndex()) {
                    if (i == groups.lastIndex && g.contains('.')) {
                        val v4 = ipv4(g) ?: return null
                        out += ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
                        out += ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
                    } else {
                        if (g.isEmpty() || g.length > 4) return null
                        out += g.asciiInt(16) ?: return null
                    }
                }
                return out
            }
            val head = words(halves[0]) ?: return null
            val tail = (if (halves.size == 2) words(halves[1]) else emptyList()) ?: return null
            val gap = 8 - head.size - tail.size
            if ((halves.size == 1 && gap != 0) || (halves.size == 2 && gap < 1)) return null
            val all = head + List(gap) { 0 } + tail
            return ByteArray(16) { i -> (all[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }
        }

        private fun cidr(s: String): Cidr? {
            val (addr, bits) = s.split('/').let { it[0] to it.getOrNull(1) }
            if (s.count { it == '/' } > 1) return null
            val ip = ipv4(addr) ?: ipv6(addr) ?: return null
            val max = ip.size * 8
            val n = if (bits == null) max else bits.asciiInt()?.takeIf { it in 0..max } ?: return null
            return Cidr(ip, n)
        }

        private fun portRange(s: String): Port? {
            val parts = s.split('-')
            val from = parts[0].asciiInt() ?: return null
            val to = if (parts.size == 1) from else parts.getOrNull(1)?.asciiInt() ?: return null
            if (parts.size > 2 || from !in 0..65535 || to !in from..65535) return null
            return Port(from, to)
        }

        private val HOST = Regex("^(\\*\\.)?[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?(\\.[a-z0-9_]([a-z0-9_-]*[a-z0-9_])?)*\\.?$")
        private val KEYWORDS = setOf("and", "or", "not", "(", ")")
    }

    /** Recursive descent: or < and < not < term. */
    private class Parser(private val t: List<String>) {
        private var i = 0

        fun run(): Filter {
            if (t.isEmpty()) throw Error("empty filter")
            val f = or()
            if (i < t.size) throw Error("unexpected '${t[i]}'")
            return f
        }

        private fun peek() = t.getOrNull(i)
        private fun next() = t.getOrNull(i++)

        private fun or(): Filter {
            var f = and()
            while (peek() == "or") { i++; f = Or(f, and()) }
            return f
        }

        private fun and(): Filter {
            var f = unary()
            while (true) {
                val p = peek() ?: break
                if (p == "and") { i++; f = And(f, unary()); continue }
                if (p == "or" || p == ")") break
                f = And(f, unary()) // side by side: and
            }
            return f
        }

        private fun unary(): Filter = when (peek()) {
            "not" -> { i++; Not(unary()) }
            "(" -> {
                i++
                val f = or()
                if (next() != ")") throw Error("missing ')'")
                f
            }
            else -> term()
        }

        private fun term(): Filter {
            val w = next() ?: throw Error("filter ends too early")
            return when (w) {
                "tcp", "udp", "icmp" -> {
                    val proto = Proto(when (w) { "tcp" -> PacketInfo.PROTO_TCP; "udp" -> PacketInfo.PROTO_UDP; else -> PacketInfo.PROTO_ICMP })
                    // `tcp 443`: a port right after the protocol
                    val port = peek()?.let { portRange(it) }
                    if (port != null && w != "icmp") { i++; And(proto, port) } else proto
                }
                "port" -> {
                    val v = next() ?: throw Error("port needs a number")
                    portRange(v) ?: throw Error("bad port '$v'")
                }
                "ip" -> {
                    val v = next() ?: throw Error("ip needs an address")
                    cidr(v) ?: throw Error("bad IP address '$v'")
                }
                "host" -> {
                    val v = next() ?: throw Error("host needs a name")
                    if (v in KEYWORDS || !HOST.matches(v)) throw Error("bad host '$v'")
                    Host(v.removePrefix("*.").removeSuffix("."))
                }
                ")" -> throw Error("unexpected ')'")
                "and", "or" -> throw Error("'$w' needs something before it")
                else -> portRange(w) ?: cidr(w) ?: throw Error("unknown word '$w'")
            }
        }
    }
}

/** Ready-made filters, after clumsy's own preset list, reworked for one app on Android. */
object FilterPresets {
    /** [use]: when to pick it, one line for the presets page. */
    class Preset(val name: String, val filter: String, val use: String)

    private const val PRIVATE = "ip 10.0.0.0/8 or ip 172.16.0.0/12 or ip 192.168.0.0/16"

    val all = listOf(
        Preset("All traffic", "", "Everything the target app sends and receives."),
        Preset("TCP only", "tcp", "Web, APIs and most app traffic; leaves UDP (games, calls, QUIC) alone."),
        Preset("UDP only", "udp", "Games, voice and video calls, QUIC, DNS."),
        Preset("Web (HTTP, HTTPS)", "tcp 80 or tcp 443", "Pages and REST APIs over TCP; QUIC still passes."),
        Preset("HTTPS and QUIC", "port 443", "All secure web traffic, TCP and UDP (HTTP/3)."),
        Preset("Game UDP (not DNS, not QUIC)", "udp and not port 53 and not port 443",
            "The game's own UDP; login, chat and downloads stay normal."),
        Preset("DNS lookups", "port 53", "Slow or failing name lookups, before any connection opens."),
        Preset("All but DNS", "not port 53", "Hit the connections, but let names resolve quickly."),
        Preset("Ping (ICMP)", "icmp", "Ping and network errors only."),
        Preset("Local network", PRIVATE, "Devices on your LAN: router, printer, a dev server on your PC."),
        Preset("Internet only", "not ($PRIVATE)", "Remote servers; your LAN stays normal."),
    )
}

/**
 * Remote address → host names, learned from what passes through the tunnel: DNS answers (the
 * name asked, CNAMEs on the way, and the A and AAAA records) and the SNI of TLS ClientHellos.
 * Apps that resolve over their own DNS-over-HTTPS still show up through SNI.
 */
object Hosts {
    private const val MAX = 4096
    /** Keyed by the address bytes (a ByteBuffer compares by content). */
    private val names = ConcurrentHashMap<ByteBuffer, Set<String>>()
    private val recent = LinkedHashSet<String>()

    fun namesOf(ip: ByteArray): Set<String> = names[ByteBuffer.wrap(ip)].orEmpty()

    /** Host names the target asked for (DNS questions, SNI), most recent first. */
    fun recent(limit: Int = 12): List<String> = synchronized(recent) { recent.toList().asReversed().take(limit) }

    fun clear() {
        names.clear()
        synchronized(recent) { recent.clear() }
    }

    /** The names the engine has seen, most recent first (it watches the packets now). */
    fun setRecent(newest: List<String>) = synchronized(recent) {
        recent.clear()
        newest.asReversed().forEach { recent.add(it) }
    }

    private fun seen(name: String) {
        val n = name.lowercase().removeSuffix(".")
        if (n.isEmpty() || !n.contains('.')) return
        synchronized(recent) {
            recent.remove(n)
            recent.add(n)
            if (recent.size > 40) recent.remove(recent.first())
        }
    }

    fun learn(ip: ByteArray, hosts: Collection<String>) {
        if (hosts.isEmpty()) return
        if (names.size > MAX) names.clear()
        names.merge(ByteBuffer.wrap(ip.copyOf()), hosts.map { it.lowercase().removeSuffix(".") }.toSet()) { a, b -> if (b.all(a::contains)) a else a + b }
    }

    /** Looks at one packet before it is filtered. Cheap for everything but DNS answers and ClientHellos. */
    fun observe(b: ByteArray, dir: Direction) {
        val info = PacketInfo.parse(b) ?: return
        val l4 = info.ipHeaderLen
        if (info.payloadLen <= 0 || b.size < l4 + 4) return
        try {
            if (dir == Direction.INBOUND && info.isUdp && Filter.u16(b, l4) == 53) {
                dnsAnswers(b, info.payloadOffset, info.totalLen)
            } else if (dir == Direction.OUTBOUND && info.isTcp && b[info.payloadOffset].toInt() == 0x16) {
                sni(b, info.payloadOffset, info.totalLen)?.let {
                    learn(b.copyOfRange(info.dstAt, info.dstAt + info.addrLen), listOf(it)); seen(it)
                }
            }
        } catch (_: IndexOutOfBoundsException) {
            // truncated or not what it looked like
        }
    }

    /** Parses a DNS response and learns every A and AAAA record under the question and CNAME names. */
    fun dnsAnswers(b: ByteArray, start: Int, end: Int) {
        if (end - start < 12) return
        val flags = Filter.u16(b, start + 2)
        if (flags and 0x8000 == 0) return // a query, not a response
        val qd = Filter.u16(b, start + 4)
        val an = Filter.u16(b, start + 6)
        var p = start + 12
        val related = mutableSetOf<String>()
        repeat(qd) {
            val (name, after) = readName(b, start, p, end)
            related += name
            p = after + 4
        }
        val asked = related.toList()
        val ips = mutableListOf<ByteArray>()
        repeat(an) {
            val (name, after) = readName(b, start, p, end)
            val type = Filter.u16(b, after)
            val len = Filter.u16(b, after + 8)
            val rdata = after + 10
            if (rdata + len > end) return@repeat
            related += name
            when {
                type == 1 && len == 4 || type == 28 && len == 16 -> ips += b.copyOfRange(rdata, rdata + len)
                type == 5 -> related += readName(b, start, rdata, end).first
            }
            p = rdata + len
        }
        related.removeAll { it.isEmpty() }
        ips.forEach { learn(it, related) }
        if (ips.isNotEmpty()) asked.forEach(::seen)
    }

    /** A DNS name at [at] (following compression pointers) and the offset just after it. */
    private fun readName(b: ByteArray, msg: Int, at: Int, end: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var p = at
        var after = -1
        var jumps = 0
        while (p < end) {
            val len = b[p].toInt() and 0xFF
            when {
                len == 0 -> { if (after < 0) after = p + 1; break }
                len and 0xC0 == 0xC0 -> {
                    if (after < 0) after = p + 2
                    if (++jumps > 16) break
                    p = msg + (((len and 0x3F) shl 8) or (b[p + 1].toInt() and 0xFF))
                }
                else -> {
                    if (sb.isNotEmpty()) sb.append('.')
                    for (k in 1..len) sb.append((b[p + k].toInt() and 0xFF).toChar())
                    p += len + 1
                }
            }
        }
        return sb.toString().lowercase() to (if (after < 0) end else after)
    }

    /** server_name of a TLS ClientHello starting at [start], if it is one and fits in this packet. */
    fun sni(b: ByteArray, start: Int, end: Int): String? {
        if (end - start < 43 || b[start].toInt() != 0x16 || b[start + 5].toInt() != 0x01) return null
        var p = start + 5 + 4 + 2 + 32 // record header, handshake header, version, random
        p += 1 + (b[p].toInt() and 0xFF)            // session id
        p += 2 + Filter.u16(b, p)                    // cipher suites
        p += 1 + (b[p].toInt() and 0xFF)            // compression methods
        val extEnd = minOf(end, p + 2 + Filter.u16(b, p))
        p += 2
        while (p + 4 <= extEnd) {
            val type = Filter.u16(b, p)
            val len = Filter.u16(b, p + 2)
            if (type == 0) {
                var q = p + 4 + 2 // server name list length
                if (q + 3 > extEnd || b[q].toInt() != 0) return null
                val nameLen = Filter.u16(b, q + 1)
                q += 3
                if (q + nameLen > end) return null
                return String(b, q, nameLen, Charsets.US_ASCII).lowercase()
            }
            p += 4 + len
        }
        return null
    }
}
