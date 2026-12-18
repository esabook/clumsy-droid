package dev.clumsydroid.impair

import java.util.Locale

/** One function's values, short, e.g. "Lag 250±20ms" or "Drop 2.5%". */
fun ClumsyConfig.fnSummary(fn: Fn): String {
    fun pct(v: Double) = if (v % 1.0 == 0.0) "${v.toInt()}%" else String.format(Locale.US, "%.1f%%", v)
    return when (fn) {
        Fn.LAG -> "Lag $lagMs" + (if (lagJitterMs > 0) "±$lagJitterMs" else "") + "ms"
        Fn.DROP -> "Drop ${pct(dropChance)}"
        Fn.THROTTLE -> "Throttle ${throttleFrameMs}ms ${pct(throttleChance)}"
        Fn.DUPLICATE -> "Dup $dupCount× ${pct(dupChance)}"
        Fn.OOD -> "OOD ${pct(oodChance)}"
        Fn.TAMPER -> "Tamper ${pct(tamperChance)}"
        Fn.RESET -> "RST ${pct(resetChance)}"
        Fn.BANDWIDTH -> if (bandwidthKBps == bandwidthUpKBps) "BW ${bandwidthKBps}KB/s"
            else "BW ↓$bandwidthKBps ↑${bandwidthUpKBps}KB/s"
    }
}

/**
 * The functions that are on, with their direction, e.g. "4G / LTE · Lag 30±7ms · Drop 0.1%",
 * or "No function on".
 */
fun ClumsyConfig.describe(): String {
    val fns = Fn.entries.filter { sw(it).enabled }.joinToString(" · ") { fn ->
        val sw = sw(fn)
        val dir = when {
            sw.inbound && sw.outbound -> ""
            sw.inbound -> " in"
            sw.outbound -> " out"
            else -> " (no direction)"
        }
        fnSummary(fn) + dir
    }.ifEmpty { "No function on" }
    return NetProfiles.match(this)?.takeIf { it.key != "off" }?.let { "${it.name} · $fns" } ?: fns
}
