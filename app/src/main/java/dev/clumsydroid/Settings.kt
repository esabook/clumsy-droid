package dev.clumsydroid

import android.content.Context
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Impairer
import dev.clumsydroid.impair.SavedProfiles
import dev.clumsydroid.impair.SavedScenarios
import dev.clumsydroid.usage.Usage
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Persisted settings: the impairment config, the target apps (none = all apps), saved profiles and scenarios. */
object Settings {
    private const val FILE = "clumsy"
    private var loaded = false

    /** At most this many target apps at once. */
    const val MAX_TARGETS = 5

    private val _targets = MutableStateFlow<List<String>>(emptyList())
    /** Package names of the apps the tunnel takes; empty means every app but this one. */
    val targets: StateFlow<List<String>> = _targets

    /** `com.a,com.b` (or `all`, blank) as a target list: trimmed, no duplicates, in order. */
    fun parseTargets(text: String?): List<String> =
        text.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "all" }.distinct()

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized
    fun load(c: Context) {
        if (loaded) return
        loaded = true
        Impairer.config = ClumsyConfig.fromJson(prefs(c).getString("config", null))
        // "target" (one package) is what versions before 0.3 stored
        _targets.value = parseTargets(prefs(c).getString("targets", null) ?: prefs(c).getString("target", null))
            .take(MAX_TARGETS)
        SavedProfiles.set(SavedProfiles.fromJson(
            prefs(c).getString("profiles", null)?.let { runCatching { JSONArray(it) }.getOrNull() }))
        SavedScenarios.set(SavedScenarios.fromJson(
            prefs(c).getString("scenarios", null)?.let { runCatching { JSONArray(it) }.getOrNull() }))
        Impairer.setFixedSeed(prefs(c).getLong("seed", 0))
        _autoRecord.value = prefs(c).getBoolean("auto_record", false)
        _saveReports.value = prefs(c).getBoolean("save_reports", true)
        val usage = prefs(c).getString("usage", null)
        applyUsage(if (usage == null) null else usage == "yes", prefs(c).getString("usage_id", "") ?: "")
    }

    /** The user's answer about usage data: true, false, or null (not asked yet). */
    fun setUsage(c: Context, yes: Boolean) {
        applyUsage(yes, "")
        prefs(c).edit().putString("usage", if (yes) "yes" else "no").putString("usage_id", Usage.installId).apply()
        if (!yes) Usage.clear(c.filesDir)
    }

    private fun applyUsage(yes: Boolean?, id: String) {
        Usage.setConsent(yes, id)
        if (Usage.available) runCatching {
            org.acra.ACRA.errorReporter.setEnabled(yes == true)
            org.acra.ACRA.errorReporter.putCustomData("install", Usage.installId)
        }
    }

    private val _autoRecord = MutableStateFlow(false)
    /** Start a capture with every VPN session. */
    val autoRecord: StateFlow<Boolean> = _autoRecord

    private val _saveReports = MutableStateFlow(true)
    /** Save an HTML report when the VPN stops. */
    val saveReports: StateFlow<Boolean> = _saveReports

    fun setAutoRecord(c: Context, on: Boolean) {
        _autoRecord.value = on
        prefs(c).edit().putBoolean("auto_record", on).apply()
    }

    fun setSaveReports(c: Context, on: Boolean) {
        _saveReports.value = on
        prefs(c).edit().putBoolean("save_reports", on).apply()
    }

    /** [seed] > 0: every run uses it; 0: a new seed each run. */
    fun setSeed(c: Context, seed: Long) {
        Impairer.setFixedSeed(seed)
        prefs(c).edit().putLong("seed", Impairer.fixedSeed.value).apply()
    }

    /** Saves a scenario made in the app; returns an error message, or null. */
    fun saveScenario(c: Context, name: String, steps: List<dev.clumsydroid.impair.Step>, loops: Int): String? =
        SavedScenarios.putSteps(name, steps, loops) ?: run { storeScenarios(c, SavedScenarios.list.value); null }

    fun saveProfile(c: Context, name: String, cfg: ClumsyConfig) = storeProfiles(c, SavedProfiles.put(name, cfg))

    fun deleteProfile(c: Context, name: String) = storeProfiles(c, SavedProfiles.remove(name))

    fun deleteScenario(c: Context, name: String) = storeScenarios(c, SavedScenarios.remove(name))

    private fun storeScenarios(c: Context, list: List<SavedScenarios.Saved>) {
        prefs(c).edit().putString("scenarios", SavedScenarios.toJson(list).toString()).apply()
    }

    private fun storeProfiles(c: Context, list: List<SavedProfiles.Saved>) {
        prefs(c).edit().putString("profiles", SavedProfiles.toJson(list).toString()).apply()
    }

    /** Everything a teammate needs to reproduce this setup on another device. */
    fun exportSetup(): String = JSONObject()
        .put("app", "clumsy")
        .put("version", 1)
        .put("targets", JSONArray(_targets.value))
        .put("target", _targets.value.joinToString(",").ifEmpty { "all" }) // for readers before 0.3
        .put("config", JSONObject(Impairer.config.toJson()))
        .put("profiles", SavedProfiles.toJson())
        .put("scenarios", SavedScenarios.toJson())
        .put("seed", Impairer.fixedSeed.value)
        .toString(2)

    /** A parsed setup file; [hasTarget] false when it names no target (the current one is kept). */
    class Setup(
        val config: ClumsyConfig?, val targets: List<String>, val hasTarget: Boolean,
        val profiles: List<SavedProfiles.Saved>, val scenarios: List<SavedScenarios.Saved> = emptyList(),
        /** The file's fixed seed, null when it has none. */
        val seed: Long? = null,
    )

    /** Reads a file written by [exportSetup]; returns the setup or an error message. */
    fun parseSetup(text: String): Pair<Setup?, String?> {
        val o = try { JSONObject(text) } catch (_: Exception) { return null to "not a Clumsy setup file" }
        if (o.optString("app") != "clumsy") return null to "not a Clumsy setup file"
        val targets = o.optJSONArray("targets")?.let { a -> (0 until a.length()).map { a.optString(it) } }
            ?.joinToString(",").let { parseTargets(it ?: o.optString("target")) }.take(MAX_TARGETS)
        return Setup(
            o.optJSONObject("config")?.let { ClumsyConfig.fromJson(it.toString()) },
            targets, o.has("targets") || o.has("target"),
            SavedProfiles.fromJson(o.optJSONArray("profiles")),
            SavedScenarios.fromJson(o.optJSONArray("scenarios")),
            if (o.has("seed")) o.optLong("seed", 0).coerceAtLeast(0) else null,
        ) to null
    }

    /** [incoming] added to [current]; same name (any case) is replaced. */
    fun mergeProfiles(current: List<SavedProfiles.Saved>, incoming: List<SavedProfiles.Saved>): List<SavedProfiles.Saved> {
        var list = current
        for (p in incoming) list = list.filterNot { it.name.equals(p.name, ignoreCase = true) } + p
        return list
    }

    /**
     * Replaces the config and target with the file's, and adds its saved profiles and scenarios
     * (replacing those with the same name). Returns an error message, or null when it worked.
     */
    fun importSetup(c: Context, text: String): String? {
        val (setup, err) = parseSetup(text)
        if (setup == null) return err
        setup.config?.let { setConfig(c, it) }
        if (setup.hasTarget) setTargets(c, setup.targets)
        val list = mergeProfiles(SavedProfiles.list.value, setup.profiles)
        SavedProfiles.set(list)
        storeProfiles(c, list)
        val scenarios = SavedScenarios.merge(SavedScenarios.list.value, setup.scenarios)
        SavedScenarios.set(scenarios)
        storeScenarios(c, scenarios)
        setup.seed?.let { setSeed(c, it) }
        return null
    }

    fun setConfig(c: Context, cfg: ClumsyConfig) {
        Impairer.config = cfg
        prefs(c).edit().putString("config", cfg.toJson()).apply()
    }

    fun setTargets(c: Context, pkgs: List<String>) {
        val list = pkgs.distinct().take(MAX_TARGETS)
        _targets.value = list
        prefs(c).edit().putString("targets", list.joinToString(",")).remove("target").apply()
    }
}
