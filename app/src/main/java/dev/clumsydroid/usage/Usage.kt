package dev.clumsydroid.usage

import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Fn
import dev.clumsydroid.impair.NetProfiles
import dev.clumsydroid.impair.SavedProfiles
import dev.clumsydroid.impair.Scenarios
import dev.clumsydroid.impair.Step
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Opt-in usage data: one summary per VPN session (which apps were tested, what kind of traffic
 * they made, which functions, presets and scenarios were used), queued as files and sent to our
 * own server. Nothing is recorded or sent unless the build has a server ([configure]) and the
 * user said yes ([consent]). What is sent is listed in docs/privacy.md; keep the two in step.
 */
object Usage {
    /** Kinds of traffic, by protocol and the remote port. */
    enum class Kind(val key: String) {
        WEB("web"), QUIC("quic"), DNS("dns"), EMAIL("email"), UDP("udp_other"), TCP("tcp_other"), ICMP("icmp"),
    }

    private val EMAIL_PORTS = setOf(25, 110, 143, 465, 587, 993, 995)
    private val WEB_PORTS = setOf(80, 443, 8080, 8443)

    /** The kind of one packet; [remotePort] is the destination port going out, the source port coming in. */
    fun kindOf(protocol: Int, remotePort: Int): Kind = when (protocol) {
        6 -> when (remotePort) {
            in WEB_PORTS -> Kind.WEB
            53, 853 -> Kind.DNS
            in EMAIL_PORTS -> Kind.EMAIL
            else -> Kind.TCP
        }
        17 -> when (remotePort) {
            443 -> Kind.QUIC
            53, 853, 5353 -> Kind.DNS
            else -> Kind.UDP
        }
        else -> Kind.ICMP
    }

    @Volatile private var url = ""
    @Volatile private var token = ""

    /** The server, from the build; blank means this build has no usage data at all. */
    fun configure(serverUrl: String, serverToken: String) {
        url = serverUrl.trimEnd('/')
        token = serverToken
    }

    val available: Boolean get() = url.isNotEmpty()

    private val _consent = MutableStateFlow<Boolean?>(null)
    /** null: not asked yet; Settings persists it. */
    val consent: StateFlow<Boolean?> = _consent

    /** A random id made when the user says yes and dropped when they say no; counts installs, not people. */
    @Volatile var installId: String = ""
        private set

    fun setConsent(yes: Boolean?, id: String = installId) {
        _consent.value = yes
        installId = if (yes == true) id.ifEmpty { java.util.UUID.randomUUID().toString() } else ""
        if (yes != true) {
            session = null
            synchronized(carry) { carry.clear() }
        }
    }

    val recording: Boolean get() = available && _consent.value == true

    // ---- the current session ----

    private class Session(val startedMs: Long, val targets: List<String>) {
        val traffic = AtomicLongArray(Kind.entries.size * 2) // packets, bytes per kind
        val functions = sortedSetOf<String>()
        val presets = sortedSetOf<String>()
        var filter = false
        var ipv4Only = false
        val scenarios = JSONArray()
        val events = sortedMapOf<String, Int>()
        val adb = sortedMapOf<String, Int>()
    }

    @Volatile private var session: Session? = null

    /** Events between sessions (e.g. opening a report afterwards), added to the next summary. */
    private val carry = sortedMapOf<String, Int>()

    fun start(targets: List<String>, nowMs: Long = System.currentTimeMillis()) {
        session = if (recording) Session(nowMs, targets).also { s ->
            synchronized(carry) { s.events.putAll(carry); carry.clear() }
        } else null
    }

    /** Counts one packet; [data] is the IP packet. The engine counts the same way (traffic_kind in
     *  rust/clumsy-core/src/engine.rs) and hands its counts to [traffic]; this stays as the reference. */
    fun packet(data: ByteArray, dir: Direction) {
        val s = session ?: return
        if (data.size < 20) return
        val v6 = (data[0].toInt() shr 4) == 6
        val proto: Int
        val ihl: Int
        if (v6) {
            if (data.size < 40) return
            proto = data[6].toInt() and 0xFF
            ihl = 40
        } else {
            proto = data[9].toInt() and 0xFF
            ihl = (data[0].toInt() and 0xF) * 4
        }
        val port = if ((proto == 6 || proto == 17) && data.size >= ihl + 4) {
            val at = if (dir == Direction.OUTBOUND) ihl + 2 else ihl
            ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)
        } else 0
        val k = kindOf(proto, port).ordinal
        s.traffic.incrementAndGet(k * 2)
        s.traffic.addAndGet(k * 2 + 1, data.size.toLong())
    }

    /** Adds counts per kind from the engine: (packets, bytes) for each [Kind], in order. */
    fun traffic(counts: LongArray) {
        val s = session ?: return
        for (i in 0 until minOf(counts.size, 2 * Kind.entries.size)) {
            if (counts[i] != 0L) s.traffic.addAndGet(i, counts[i])
        }
    }

    /** Notes the functions, preset and options in force; called whenever the config changes. */
    fun config(cfg: ClumsyConfig) {
        val s = session ?: return
        synchronized(s) {
            Fn.entries.filter { cfg.sw(it).enabled }.forEach { s.functions += it.name.lowercase() }
            NetProfiles.match(cfg)?.key?.takeIf { it != "off" }?.let { s.presets += it }
                ?: SavedProfiles.match(cfg)?.let { s.presets += "saved" }
            if (cfg.filter.isNotBlank()) s.filter = true
            if (cfg.ipv4Only) s.ipv4Only = true
        }
    }

    /** A scenario run; saved and ad-hoc names are the user's own words, so only built-in keys are kept. */
    fun scenario(name: String, steps: List<Step>, loops: Int, fixedSeed: Boolean, again: Boolean) {
        val s = session ?: return
        val key = Scenarios.all.firstOrNull { it.name == name }?.key
            ?: if (dev.clumsydroid.impair.SavedScenarios.byName(name) != null) "saved" else "steps"
        synchronized(s) {
            s.scenarios.put(JSONObject().put("name", key).put("steps", steps.size).put("loops", loops)
                .put("custom_values", steps.any { it is Step.Values }).put("cuts", steps.count { it == Step.Cut })
                .put("fixed_seed", fixedSeed).put("again", again))
        }
    }

    /** pause, cut, next, cancel, capture, report_open, panel, ... */
    fun event(name: String) {
        val s = session
        if (s == null) {
            if (recording) synchronized(carry) { carry[name] = (carry[name] ?: 0) + 1 }
            return
        }
        synchronized(s) { s.events[name] = (s.events[name] ?: 0) + 1 }
    }

    fun adb(action: String) {
        val s = session ?: return
        synchronized(s) { s.adb[action] = (s.adb[action] ?: 0) + 1 }
    }

    /** Ends the session; its summary, or null when nothing was recorded. */
    fun stop(meta: Meta, nowMs: Long = System.currentTimeMillis()): JSONObject? {
        val s = session ?: return null
        session = null
        if (!recording) return null
        return synchronized(s) {
            val traffic = JSONObject()
            Kind.entries.forEach { k ->
                val p = s.traffic.get(k.ordinal * 2)
                if (p > 0) traffic.put(k.key, JSONObject().put("packets", p).put("bytes", s.traffic.get(k.ordinal * 2 + 1)))
            }
            JSONObject()
                .put("v", 1)
                .put("install", installId)
                .put("app", meta.appVersion).put("app_code", meta.appCode)
                .put("android", meta.sdk).put("device", meta.device)
                .put("duration_s", (nowMs - s.startedMs) / 1000)
                .put("all_apps", s.targets.isEmpty())
                .put("targets", JSONArray(s.targets))
                .put("traffic", traffic)
                .put("functions", JSONArray(s.functions.toList()))
                .put("presets", JSONArray(s.presets.toList()))
                .put("filter", s.filter).put("ipv4_only", s.ipv4Only)
                .put("scenarios", s.scenarios)
                .put("events", JSONObject(s.events as Map<*, *>))
                .put("adb", JSONObject(s.adb as Map<*, *>))
        }
    }

    class Meta(val appVersion: String, val appCode: Int, val sdk: Int, val device: String)

    // ---- the queue ----

    /** At most this many unsent summaries are kept. */
    const val KEEP = 30

    fun queueDir(filesDir: File) = File(filesDir, "usage")

    /** Writes [summary] to the queue, dropping the oldest beyond [KEEP]. */
    fun enqueue(filesDir: File, summary: JSONObject, nowMs: Long = System.currentTimeMillis()) {
        val dir = queueDir(filesDir).apply { mkdirs() }
        val tmp = File(dir, "session-$nowMs.tmp")
        tmp.writeText(summary.toString())
        tmp.renameTo(File(dir, "session-$nowMs.json"))
        pending(filesDir).drop(KEEP).forEach { it.delete() } // newest first: the oldest go
    }

    /** Unsent summaries, newest first. */
    fun pending(filesDir: File): List<File> =
        queueDir(filesDir).listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedByDescending { it.name }

    /** Drops every queued summary (the user said no). */
    fun clear(filesDir: File) {
        queueDir(filesDir).listFiles().orEmpty().forEach { it.delete() }
    }

    /** Sends what is queued, oldest first; stops at the first failure and keeps the rest for later. Blocking. */
    fun flush(filesDir: File, post: (String, String) -> Boolean = ::post): Unit = synchronized(flushLock) {
        // One sender at a time: two threads (session end, app start) would send a file twice.
        if (!recording) return
        for (f in pending(filesDir).reversed()) {
            val ok = runCatching { post("$url/session", f.readText()) }.getOrDefault(false)
            if (!ok) return
            f.delete()
        }
    }

    private val flushLock = Any()

    /** POSTs JSON with the build's token; true on 2xx. */
    private fun post(to: String, body: String): Boolean {
        val c = URL(to).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = "POST"
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Basic " +
                java.util.Base64.getEncoder().encodeToString("clumsy:$token".toByteArray()))
            c.outputStream.use { it.write(body.toByteArray()) }
            c.responseCode in 200..299
        } finally {
            c.disconnect()
        }
    }

    /** [flush] on a background thread. */
    fun flushAsync(filesDir: File) {
        if (!recording) return
        Thread({ flush(filesDir) }, "usage-send").apply { isDaemon = true }.start()
    }
}
