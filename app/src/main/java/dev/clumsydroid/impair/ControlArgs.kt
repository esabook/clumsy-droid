package dev.clumsydroid.impair

/**
 * Parses the string extras of the adb control interface into a config. Every value is a
 * string so agents can always use `--es`:
 *
 *   lag=<ms>[:<jitter ms>]   drop=<pct>               throttle=<ms>:<pct>[:drop]
 *   duplicate=<count>:<pct>  ood=<pct>                tamper=<pct>[:nochecksum]
 *   reset=<pct>              bandwidth=<KB/s>[:<upload KB/s>]
 *
 * `profile=<key>` (3g, 4g, offline, ... see NetProfiles) is applied before the other keys.
 *
 * A value turns the function on; the value `off` turns it off.
 * `<function>_dir=in|out|both` picks directions (default both when a function is set).
 * `off=lag,drop` or `off=all` turns functions off; `clear=true` starts from the defaults.
 * `filter=<expression>` limits the functions to matching packets (see Filter); `filter=all` clears it.
 * Unknown keys and bad values are reported, and nothing is applied in that case.
 */
object ControlArgs {
    val FN_KEYS: Map<String, Fn> = mapOf(
        "lag" to Fn.LAG, "drop" to Fn.DROP, "throttle" to Fn.THROTTLE, "duplicate" to Fn.DUPLICATE,
        "ood" to Fn.OOD, "tamper" to Fn.TAMPER, "reset" to Fn.RESET, "bandwidth" to Fn.BANDWIDTH,
    )
    private val OTHER_KEYS = setOf("off", "clear", "target", "filter", "profile", "ipv6", "seed")

    class Result(val config: ClumsyConfig, val errors: List<String>)

    fun apply(base: ClumsyConfig, args: Map<String, String>): Result {
        val errors = mutableListOf<String>()
        var c = if (args["clear"]?.lowercase() == "true") ClumsyConfig() else base

        // A network profile first, so other keys in the same command can adjust it.
        args["profile"]?.let { v ->
            val p = NetProfiles.byKey(v)
            val saved = if (p == null) SavedProfiles.byName(v) else null
            when {
                p != null -> c = p.apply(c)
                saved != null -> c = saved.applyTo(c)
                else -> errors += "profile: unknown '$v', use one of " +
                    (NetProfiles.all.map { it.key } + SavedProfiles.list.value.map { it.name }).joinToString(", ")
            }
        }

        for (k in args.keys) {
            val known = k in FN_KEYS || k in OTHER_KEYS || (k.endsWith("_dir") && k.removeSuffix("_dir") in FN_KEYS)
            if (!known) errors += "unknown key '$k'"
        }

        args["off"]?.let { v ->
            val names = v.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val fns = if (names == listOf("all")) Fn.entries else names.mapNotNull { n ->
                FN_KEYS[n] ?: run { errors += "off: unknown function '$n'"; null }
            }
            fns.forEach { c = c.with(it, c.sw(it).copy(enabled = false)) }
        }

        args["ipv6"]?.let { v ->
            when (v.trim().lowercase()) {
                "on", "true" -> c = c.copy(ipv4Only = false)
                "off", "false" -> c = c.copy(ipv4Only = true)
                else -> errors += "ipv6: use on or off"
            }
        }

        args["filter"]?.let { v ->
            val t = v.trim()
            if (t.isEmpty() || t.lowercase() in setOf("all", "off", "none")) c = c.copy(filter = "")
            else Filter.check(t)?.let { errors += "filter: $it" } ?: run { c = c.copy(filter = Filter.normalize(t)) }
        }

        for ((key, fn) in FN_KEYS) {
            val raw = args[key]?.trim()?.lowercase()
            if (raw != null) {
                if (raw == "off") {
                    c = c.with(fn, c.sw(fn).copy(enabled = false))
                } else {
                    val parsed = parseValue(fn, raw, c)
                    if (parsed == null) errors += "$key: bad value '$raw'"
                    else c = parsed.with(fn, FnSwitch(enabled = true))
                }
            }
            val dir = args["${key}_dir"]?.trim()?.lowercase()
            if (dir != null) {
                val s = c.sw(fn)
                c = when (dir) {
                    "in" -> c.with(fn, s.copy(inbound = true, outbound = false))
                    "out" -> c.with(fn, s.copy(inbound = false, outbound = true))
                    "both" -> c.with(fn, s.copy(inbound = true, outbound = true))
                    else -> { errors += "${key}_dir: use in, out or both"; c }
                }
            }
        }
        return Result(if (errors.isEmpty()) c else base, errors)
    }

    private fun parseValue(fn: Fn, v: String, c: ClumsyConfig): ClumsyConfig? {
        val p = v.split(':').map { it.trim() }
        fun int(i: Int, r: IntRange) = p.getOrNull(i)?.toIntOrNull()?.takeIf { it in r }
        fun pct(i: Int) = p.getOrNull(i)?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }
        return when (fn) {
            Fn.LAG -> {
                val ms = int(0, 0..15000) ?: return null
                val jitter = if (p.size > 1) int(1, 0..15000) ?: return null else 0
                if (p.size > 2) null else c.copy(lagMs = ms, lagJitterMs = jitter)
            }
            Fn.DROP -> pct(0)?.takeIf { p.size == 1 }?.let { c.copy(dropChance = it) }
            Fn.OOD -> pct(0)?.takeIf { p.size == 1 }?.let { c.copy(oodChance = it) }
            Fn.RESET -> pct(0)?.takeIf { p.size == 1 }?.let { c.copy(resetChance = it) }
            Fn.BANDWIDTH -> {
                val down = int(0, 0..99999) ?: return null
                val up = if (p.size > 1) int(1, 0..99999) ?: return null else down
                if (p.size > 2) null else c.copy(bandwidthKBps = down, bandwidthUpKBps = up)
            }
            Fn.THROTTLE -> {
                val ms = int(0, 0..1000) ?: return null
                val ch = pct(1) ?: return null
                val drop = when (p.getOrNull(2)) { null -> false; "drop" -> true; else -> return null }
                if (p.size > 3) null else c.copy(throttleFrameMs = ms, throttleChance = ch, throttleDrop = drop)
            }
            Fn.DUPLICATE -> {
                val n = int(0, 2..50) ?: return null
                val ch = pct(1) ?: return null
                if (p.size != 2) null else c.copy(dupCount = n, dupChance = ch)
            }
            Fn.TAMPER -> {
                val ch = pct(0) ?: return null
                val checksum = when (p.getOrNull(1)) { null -> true; "nochecksum" -> false; else -> return null }
                if (p.size > 2) null else c.copy(tamperChance = ch, tamperChecksum = checksum)
            }
        }
    }

    /** Compact JSON status for agents. */
    fun status(running: Boolean, targets: List<String>, cfg: ClumsyConfig): String {
        val o = org.json.JSONObject()
        o.put("running", running)
        o.put("paused", Impairer.paused)
        o.put("target", targets.joinToString(",").ifEmpty { "all" })
        o.put("targets", org.json.JSONArray(targets))
        o.put("profile", NetProfiles.match(cfg)?.key ?: SavedProfiles.match(cfg)?.name ?: "custom")
        o.put("scenario", ScenarioRunner.state.value?.let { s ->
            org.json.JSONObject().put("name", s.name).put("step", s.index + 1).put("of", s.total).put("now", s.step)
                .put("remaining_s", (s.stepLeft() + 999) / 1000)
                .put("loop", s.loop + 1).put("loops", s.loops)
                .put("next", s.next ?: org.json.JSONObject.NULL)
                .put("total_remaining_s", (s.totalLeft() + 999) / 1000)
                .put("paused", s.paused).put("seed", s.seed)
        } ?: org.json.JSONObject.NULL)
        o.put("seed", Impairer.seed)
        o.put("fixed_seed", Impairer.fixedSeed.value.takeIf { it > 0 } ?: org.json.JSONObject.NULL)
        // the file being recorded; when done: adb exec-out content read --uri <uri> > app.pcap
        o.put("capture", Capture.state.value?.let { r ->
            org.json.JSONObject().put("file", "files/captures/" + r.file.name)
                .put("uri", "content://dev.clumsydroid.shell/captures/" + r.file.name)
                .put("packets", r.packets).put("bytes", r.bytes)
        } ?: org.json.JSONObject.NULL)
        o.put("config", org.json.JSONObject(cfg.toJson()))
        val hits = org.json.JSONObject()
        Fn.entries.forEach { hits.put(it.name.lowercase(), Impairer.hits.get(it.ordinal)) }
        o.put("hits", hits)
        o.put("packets_in", Impairer.packets.get(Direction.INBOUND.ordinal))
        o.put("packets_out", Impairer.packets.get(Direction.OUTBOUND.ordinal))
        return o.toString()
    }
}
