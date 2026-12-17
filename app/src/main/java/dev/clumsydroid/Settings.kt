package dev.clumsydroid

import android.content.Context
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Impairer
import dev.clumsydroid.impair.SavedProfiles
import dev.clumsydroid.impair.SavedScenarios
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Persisted settings: the impairment config, the target app (null = all apps), saved profiles and scenarios. */
object Settings {
    private const val FILE = "clumsy"
    private var loaded = false

    private val _target = MutableStateFlow<String?>(null)
    val target: StateFlow<String?> = _target

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized
    fun load(c: Context) {
        if (loaded) return
        loaded = true
        Impairer.config = ClumsyConfig.fromJson(prefs(c).getString("config", null))
        _target.value = prefs(c).getString("target", null)
        SavedProfiles.set(SavedProfiles.fromJson(
            prefs(c).getString("profiles", null)?.let { runCatching { JSONArray(it) }.getOrNull() }))
        SavedScenarios.set(SavedScenarios.fromJson(
            prefs(c).getString("scenarios", null)?.let { runCatching { JSONArray(it) }.getOrNull() }))
    }

    fun saveProfile(c: Context, name: String, cfg: ClumsyConfig) = storeProfiles(c, SavedProfiles.put(name, cfg))

    fun deleteProfile(c: Context, name: String) = storeProfiles(c, SavedProfiles.remove(name))

    /** Saves `name = steps`; returns an error message, or null. */
    fun saveScenario(c: Context, text: String): String? =
        SavedScenarios.putText(text) ?: run { storeScenarios(c, SavedScenarios.list.value); null }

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
        .put("target", _target.value ?: "all")
        .put("config", JSONObject(Impairer.config.toJson()))
        .put("profiles", SavedProfiles.toJson())
        .put("scenarios", SavedScenarios.toJson())
        .toString(2)

    /** A parsed setup file. [target] is null when the file names none (keep the current one). */
    class Setup(
        val config: ClumsyConfig?, val target: String?, val hasTarget: Boolean,
        val profiles: List<SavedProfiles.Saved>, val scenarios: List<SavedScenarios.Saved> = emptyList(),
    )

    /** Reads a file written by [exportSetup]; returns the setup or an error message. */
    fun parseSetup(text: String): Pair<Setup?, String?> {
        val o = try { JSONObject(text) } catch (_: Exception) { return null to "not a Clumsy setup file" }
        if (o.optString("app") != "clumsy") return null to "not a Clumsy setup file"
        val target = o.optString("target").takeUnless { it.isBlank() || it == "all" }
        return Setup(
            o.optJSONObject("config")?.let { ClumsyConfig.fromJson(it.toString()) },
            target, o.has("target"),
            SavedProfiles.fromJson(o.optJSONArray("profiles")),
            SavedScenarios.fromJson(o.optJSONArray("scenarios")),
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
        if (setup.hasTarget) setTarget(c, setup.target)
        val list = mergeProfiles(SavedProfiles.list.value, setup.profiles)
        SavedProfiles.set(list)
        storeProfiles(c, list)
        val scenarios = SavedScenarios.merge(SavedScenarios.list.value, setup.scenarios)
        SavedScenarios.set(scenarios)
        storeScenarios(c, scenarios)
        return null
    }

    fun setConfig(c: Context, cfg: ClumsyConfig) {
        Impairer.config = cfg
        prefs(c).edit().putString("config", cfg.toJson()).apply()
    }

    fun setTarget(c: Context, pkg: String?) {
        _target.value = pkg
        prefs(c).edit().putString("target", pkg).apply()
    }
}
