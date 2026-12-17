package dev.clumsydroid.impair

/**
 * Ready-made network conditions (2G, 4G, weak Wi-Fi, ...). Applying one sets Lag (with jitter),
 * Drop and Bandwidth in both directions and turns every other function off; the filter and the
 * other functions' values are kept. Values are typical figures, not measurements of a network.
 *
 * [rttMs] and [jitterMs] are for a round trip, so each direction gets half. [lossPct] applies per
 * packet in each direction. Speeds are in kbit/s, as networks are usually described.
 */
object NetProfiles {
    class Profile(
        val key: String,
        val name: String,
        val downKbps: Int = 0,
        val upKbps: Int = 0,
        val rttMs: Int = 0,
        val jitterMs: Int = 0,
        val lossPct: Double = 0.0,
    ) {
        /** Short description for lists, e.g. "RTT 200 ±40 ms · 1% loss · 750/250 kbps". */
        val summary: String
            get() = buildList {
                if (rttMs > 0) add("RTT $rttMs" + (if (jitterMs > 0) " ±$jitterMs" else "") + " ms")
                if (lossPct > 0) add("${fmt(lossPct)}% loss")
                if (downKbps > 0) add("${speed(downKbps)}/${speed(upKbps)}")
            }.joinToString(" · ").ifEmpty { "no impairment" }

        fun apply(c: ClumsyConfig): ClumsyConfig {
            var out = Fn.entries.fold(c) { acc, fn -> acc.with(fn, FnSwitch()) }
            val both = FnSwitch(enabled = true)
            if (rttMs > 0 || jitterMs > 0) out = out.copy(lagMs = rttMs / 2, lagJitterMs = jitterMs / 2).with(Fn.LAG, both)
            if (lossPct > 0) out = out.copy(dropChance = lossPct).with(Fn.DROP, both)
            if (downKbps > 0 || upKbps > 0) {
                out = out.copy(bandwidthKBps = kBps(downKbps), bandwidthUpKBps = kBps(upKbps)).with(Fn.BANDWIDTH, both)
            }
            return out
        }

        fun matches(c: ClumsyConfig) = apply(c) == c
    }

    val all = listOf(
        Profile("off", "Off"),
        Profile("2g", "2G (GPRS)", 50, 25, rttMs = 600, jitterMs = 120, lossPct = 2.0),
        Profile("edge", "EDGE", 200, 100, rttMs = 400, jitterMs = 80, lossPct = 1.5),
        Profile("3g", "3G", 750, 250, rttMs = 200, jitterMs = 40, lossPct = 1.0),
        Profile("4g", "4G / LTE", 12000, 4000, rttMs = 60, jitterMs = 15, lossPct = 0.1),
        Profile("5g", "5G", 50000, 10000, rttMs = 30, jitterMs = 6),
        Profile("weak-wifi", "Weak Wi-Fi", 1000, 500, rttMs = 80, jitterMs = 30, lossPct = 1.0),
        Profile("busy-wifi", "Congested Wi-Fi", 2000, 1000, rttMs = 150, jitterMs = 80, lossPct = 5.0),
        Profile("satellite", "Satellite (GEO)", 5000, 1000, rttMs = 650, jitterMs = 30, lossPct = 0.5),
        Profile("offline", "Offline (connected, nothing gets through)", lossPct = 100.0),
    )

    fun byKey(key: String): Profile? = all.firstOrNull { it.key == key.trim().lowercase() }

    /** The profile the config currently is, or null for anything else ("custom"). */
    fun match(c: ClumsyConfig): Profile? = all.firstOrNull { it.matches(c) }

    private fun kBps(kbps: Int) = if (kbps <= 0) 0 else maxOf(1, (kbps + 4) / 8)
    private fun fmt(v: Double) = if (v % 1.0 == 0.0) v.toInt().toString() else v.toString()
    private fun speed(kbps: Int) = if (kbps >= 1000 && kbps % 1000 == 0) "${kbps / 1000} Mbps"
        else if (kbps >= 1000) "${fmt(kbps / 1000.0)} Mbps" else "$kbps kbps"
}
