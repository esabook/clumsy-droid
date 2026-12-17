package dev.clumsydroid.impair

import org.json.JSONObject

enum class Direction { INBOUND, OUTBOUND }

/** The functions of clumsy, in the order clumsy applies them (src/main.c). */
enum class Fn(val title: String) {
    LAG("Lag"),
    DROP("Drop"),
    THROTTLE("Throttle"),
    DUPLICATE("Duplicate"),
    OOD("Out of order"),
    TAMPER("Tamper"),
    RESET("Set TCP RST"),
    BANDWIDTH("Bandwidth"),
}

data class FnSwitch(
    val enabled: Boolean = false,
    val inbound: Boolean = true,
    val outbound: Boolean = true,
) {
    fun appliesTo(dir: Direction) =
        enabled && (if (dir == Direction.INBOUND) inbound else outbound)
}

/**
 * Everything on the single screen. Defaults and ranges follow clumsy 0.3
 * (lag.c, drop.c, throttle.c, duplicate.c, ood.c, tamper.c, reset.c, bandwidth.c).
 * Chances are percentages, 0..100.
 */
data class ClumsyConfig(
    val switches: Map<Fn, FnSwitch> = Fn.entries.associateWith { FnSwitch() },
    val lagMs: Int = 50,                 // 0..15000
    /** Random ± variation of the lag per packet; packet order is kept (Out of order reorders). */
    val lagJitterMs: Int = 0,            // 0..15000
    val dropChance: Double = 10.0,
    val throttleFrameMs: Int = 30,       // 0..1000
    val throttleChance: Double = 10.0,
    val throttleDrop: Boolean = false,
    val dupCount: Int = 2,               // 2..50
    val dupChance: Double = 10.0,
    val oodChance: Double = 10.0,
    val tamperChance: Double = 10.0,
    val tamperChecksum: Boolean = true,
    val resetChance: Double = 0.0,
    /** Bandwidth limit for inbound (download) packets. */
    val bandwidthKBps: Int = 10,         // 0..99999
    /** Bandwidth limit for outbound (upload) packets. */
    val bandwidthUpKBps: Int = 10,       // 0..99999
    /** Only matching packets are impaired; blank means all of the target's traffic (see Filter). */
    val filter: String = "",
    /** Behave like a network without IPv6: IPv6 is dropped and DNS AAAA lookups answered empty. */
    val ipv4Only: Boolean = false,
) {
    fun sw(fn: Fn): FnSwitch = switches[fn] ?: FnSwitch()

    fun with(fn: Fn, s: FnSwitch) = copy(switches = switches + (fn to s))

    val anyEnabled: Boolean get() = switches.values.any { it.enabled }

    fun toJson(): String = JSONObject().apply {
        val sw = JSONObject()
        for ((fn, s) in switches) {
            sw.put(fn.name, JSONObject().put("on", s.enabled).put("in", s.inbound).put("out", s.outbound))
        }
        put("switches", sw)
        put("lagMs", lagMs)
        put("lagJitterMs", lagJitterMs)
        put("dropChance", dropChance)
        put("throttleFrameMs", throttleFrameMs)
        put("throttleChance", throttleChance)
        put("throttleDrop", throttleDrop)
        put("dupCount", dupCount)
        put("dupChance", dupChance)
        put("oodChance", oodChance)
        put("tamperChance", tamperChance)
        put("tamperChecksum", tamperChecksum)
        put("resetChance", resetChance)
        put("bandwidthKBps", bandwidthKBps)
        put("bandwidthUpKBps", bandwidthUpKBps)
        put("filter", filter)
        put("ipv4Only", ipv4Only)
    }.toString()

    companion object {
        fun fromJson(text: String?): ClumsyConfig {
            if (text.isNullOrBlank()) return ClumsyConfig()
            return try {
                val o = JSONObject(text)
                val d = ClumsyConfig()
                val sw = o.optJSONObject("switches")
                val switches = Fn.entries.associateWith { fn ->
                    val s = sw?.optJSONObject(fn.name)
                    if (s == null) FnSwitch()
                    else FnSwitch(s.optBoolean("on"), s.optBoolean("in", true), s.optBoolean("out", true))
                }
                ClumsyConfig(
                    switches = switches,
                    lagMs = o.optInt("lagMs", d.lagMs).coerceIn(0, 15000),
                    lagJitterMs = o.optInt("lagJitterMs", d.lagJitterMs).coerceIn(0, 15000),
                    dropChance = o.optDouble("dropChance", d.dropChance).pct(),
                    throttleFrameMs = o.optInt("throttleFrameMs", d.throttleFrameMs).coerceIn(0, 1000),
                    throttleChance = o.optDouble("throttleChance", d.throttleChance).pct(),
                    throttleDrop = o.optBoolean("throttleDrop", d.throttleDrop),
                    dupCount = o.optInt("dupCount", d.dupCount).coerceIn(2, 50),
                    dupChance = o.optDouble("dupChance", d.dupChance).pct(),
                    oodChance = o.optDouble("oodChance", d.oodChance).pct(),
                    tamperChance = o.optDouble("tamperChance", d.tamperChance).pct(),
                    tamperChecksum = o.optBoolean("tamperChecksum", d.tamperChecksum),
                    resetChance = o.optDouble("resetChance", d.resetChance).pct(),
                    bandwidthKBps = o.optInt("bandwidthKBps", d.bandwidthKBps).coerceIn(0, 99999),
                    // Configs saved before the split had one limit for both directions.
                    bandwidthUpKBps = o.optInt("bandwidthUpKBps", o.optInt("bandwidthKBps", d.bandwidthUpKBps))
                        .coerceIn(0, 99999),
                    filter = o.optString("filter", "").let { f ->
                        if (Filter.check(f) == null) Filter.normalize(f) else ""
                    },
                    ipv4Only = o.optBoolean("ipv4Only", false),
                )
            } catch (_: Exception) {
                ClumsyConfig()
            }
        }

        private fun Double.pct() = if (isNaN()) 0.0 else coerceIn(0.0, 100.0)
    }
}
