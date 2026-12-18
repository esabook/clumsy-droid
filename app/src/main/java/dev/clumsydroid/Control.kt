package dev.clumsydroid

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log
import dev.clumsydroid.impair.ControlArgs

/**
 * adb control interface, for scripts and AI agents. Both entry points require
 * android.permission.DUMP, which adb shell has and ordinary apps do not.
 *
 *   # change functions live, or read status (no UI, the app under test keeps running)
 *   adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a set --es lag 300 --es drop 5
 *   adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a status
 *   adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a pause    # or resume
 *   adb shell am broadcast -n dev.clumsydroid/.ControlReceiver -a capture  # pcap; capture-stop ends it
 *
 *   # start / stop the VPN (needs an activity: Android blocks starting it from the background)
 *   adb shell am start -n dev.clumsydroid/.ControlActivity -a start --es target com.example.app
 *   adb shell am start -n dev.clumsydroid/.ControlActivity -a stop
 *
 * See ControlArgs for the keys. Results are JSON: {"ok":true,...} or {"ok":false,"error":...}.
 */
object Control {
    private const val TAG = "ClumsyControl"

    /** Runs one command; returns the JSON reply. Starting needs a foreground context. */
    fun handle(context: Context, action: String?, extras: Bundle?, canStart: Boolean): Pair<Boolean, String> {
        Settings.load(context)
        val args = extras?.keySet().orEmpty().mapNotNull { k ->
            (extras?.get(k))?.let { k to it.toString() }
        }.toMap()
        val act = action?.substringAfterLast('.')?.lowercase()
        act?.let { dev.clumsydroid.usage.Usage.adb(it) }

        val parsed = ControlArgs.apply(dev.clumsydroid.impair.Impairer.config,
            if (act == "scenario") emptyMap() else args - "target")
        if (parsed.errors.isNotEmpty()) return fail(parsed.errors.joinToString("; "))
        // seed=<n> fixes the seed of every run, seed=auto takes a new one each time (set and start).
        val seedArg = if (act == "set" || act == "start") args["seed"] else null
        val fixedSeed = seedArg?.let { v ->
            if (v.trim().lowercase() == "auto") 0L
            else v.trim().toLongOrNull()?.takeIf { it > 0 } ?: return fail("seed: a positive whole number, or auto")
        }
        fixedSeed?.let { Settings.setSeed(context, it) }

        when (act) {
            "status" -> {}
            "set" -> Settings.setConfig(context, parsed.config)
            "pause", "resume" -> {
                Settings.setConfig(context, parsed.config)
                ClumsyVpnService.setPaused(context, act == "pause")
                // The reply's status shows the scenario already frozen (or running again).
                dev.clumsydroid.impair.ScenarioRunner.awaitState { it == null || it.paused == (act == "pause") }
            }
            "start" -> {
                if (!canStart) return fail("start needs: am start -n dev.clumsydroid/.ControlActivity -a start")
                if (VpnService.prepare(context) != null) {
                    return fail("VPN consent missing: open Clumsy once and press Start, " +
                        "or run: adb shell appops set dev.clumsydroid ACTIVATE_VPN allow")
                }
                val targets = args["target"]?.let(Settings::parseTargets)
                if (targets != null && targets.size > Settings.MAX_TARGETS) {
                    return fail("target: at most ${Settings.MAX_TARGETS} apps, got ${targets.size}")
                }
                Settings.setConfig(context, parsed.config)
                targets?.let { Settings.setTargets(context, it) }
                ClumsyVpnService.start(context, Settings.targets.value)
            }
            "scenario" -> {
                if (!ClumsyVpnService.running.value) return fail("scenario needs the VPN running: start it first")
                val key = args["scenario"]
                val stepsText = args["steps"]
                val max = dev.clumsydroid.impair.Scenario.MAX_LOOPS
                val loops = args["loops"]?.let { v ->
                    v.trim().toIntOrNull()?.takeIf { it in 1..max } ?: return fail("loops: 1 to $max")
                }
                val seed = args["seed"]?.let { v ->
                    v.trim().toLongOrNull()?.takeIf { it > 0 } ?: return fail("seed: a positive whole number")
                }
                when {
                    key != null -> {
                        val sc = dev.clumsydroid.impair.Scenarios.find(key) ?: return fail("scenario: unknown '$key', use one of " +
                            (dev.clumsydroid.impair.Scenarios.all.map { it.key } +
                                dev.clumsydroid.impair.SavedScenarios.list.value.map { it.name }).joinToString(", ") +
                            ", or steps=<profile>:<s>,...")
                        dev.clumsydroid.impair.ScenarioRunner.start(sc.name, sc.steps, loops ?: sc.loops, seed)
                    }
                    stepsText != null -> {
                        var err: String? = null
                        val steps = dev.clumsydroid.impair.Scenarios.parseSteps(stepsText) { err = it }
                            ?: return fail("steps: $err")
                        dev.clumsydroid.impair.ScenarioRunner.start(args["name"] ?: "Steps", steps, loops ?: 1, seed)
                    }
                    else -> return fail("scenario needs scenario=<key> or steps=<profile>:<seconds>,...")
                }
            }
            "cancel" -> dev.clumsydroid.impair.ScenarioRunner.cancel()
            "next" -> {
                val r = dev.clumsydroid.impair.ScenarioRunner
                val before = r.state.value
                if (!r.next()) return fail("next: no scenario is running")
                r.awaitState { it !== before }
            }
            "again" -> {
                if (!ClumsyVpnService.running.value) return fail("again needs the VPN running: start it first")
                if (!dev.clumsydroid.impair.ScenarioRunner.again()) return fail("again: no scenario has run yet")
            }
            "cut" -> if (!ClumsyVpnService.cutAll()) return fail("cut needs the VPN running")
            "capture" -> {
                if (!ClumsyVpnService.running.value) return fail("capture needs the VPN running")
                if (dev.clumsydroid.impair.Capture.state.value == null) dev.clumsydroid.impair.Capture.start(context.filesDir)
            }
            "capture-stop" -> dev.clumsydroid.impair.Capture.stop()
            "stop" -> {
                if (!canStart) return fail("stop needs: am start -n dev.clumsydroid/.ControlActivity -a stop")
                ClumsyVpnService.stop(context)
            }
            else -> return fail("unknown action '$action': use set, status, pause, resume, scenario, next, cancel, again, cut, capture, capture-stop, start or stop")
        }
        // A start/stop takes effect asynchronously; "running" reports the state before it.
        val status = ControlArgs.status(ClumsyVpnService.running.value, Settings.targets.value,
            dev.clumsydroid.impair.Impairer.config)
        val reply = "{\"ok\":true,\"action\":\"$act\",\"status\":$status}"
        Log.i(TAG, reply)
        return true to reply
    }

    private fun fail(msg: String): Pair<Boolean, String> {
        val reply = org.json.JSONObject().put("ok", false).put("error", msg).toString()
        Log.w(TAG, reply)
        return false to reply
    }
}

class ControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (ok, reply) = Control.handle(context, intent.action, intent.extras, canStart = false)
        resultCode = if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED
        resultData = reply
    }
}

/** Invisible activity, finishes at once; only used to start or stop the VPN from adb. */
class ControlActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Control.handle(this, intent.action, intent.extras, canStart = true)
        finish()
        overridePendingTransition(0, 0)
    }
}
