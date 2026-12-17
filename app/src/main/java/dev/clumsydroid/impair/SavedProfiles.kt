package dev.clumsydroid.impair

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Network profiles the user saved: every function's switches and values, without the filter
 * (the filter belongs to the app under test, not to the network). Persisted by Settings.
 */
object SavedProfiles {
    class Saved(val name: String, val config: ClumsyConfig) {
        /** This profile's functions with [base]'s filter. */
        fun applyTo(base: ClumsyConfig) = config.copy(filter = base.filter)
        fun matches(c: ClumsyConfig) = applyTo(c) == c
    }

    private val _list = MutableStateFlow<List<Saved>>(emptyList())
    val list: StateFlow<List<Saved>> = _list

    fun byName(name: String): Saved? = _list.value.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    fun match(c: ClumsyConfig): Saved? = _list.value.firstOrNull { it.matches(c) }

    /** Adds or replaces (same name, any case) and returns the new list. */
    fun put(name: String, c: ClumsyConfig): List<Saved> {
        val n = name.trim()
        val next = _list.value.filterNot { it.name.equals(n, ignoreCase = true) } + Saved(n, c.copy(filter = ""))
        _list.value = next
        return next
    }

    fun remove(name: String): List<Saved> {
        _list.value = _list.value.filterNot { it.name == name }
        return _list.value
    }

    fun set(list: List<Saved>) {
        _list.value = list
    }

    fun toJson(list: List<Saved> = _list.value): JSONArray = JSONArray().apply {
        list.forEach { put(JSONObject().put("name", it.name).put("config", JSONObject(it.config.toJson()))) }
    }

    fun fromJson(a: JSONArray?): List<Saved> = buildList {
        if (a == null) return@buildList
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            if (name.isEmpty() || NetProfiles.byKey(name) != null) continue
            add(Saved(name, ClumsyConfig.fromJson(o.optJSONObject("config")?.toString()).copy(filter = "")))
        }
    }.distinctBy { it.name.lowercase() }
}
