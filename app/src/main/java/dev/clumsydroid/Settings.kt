package dev.clumsydroid

import android.content.Context
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Impairer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Persisted settings: the impairment config and the target app (null = all apps). */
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
