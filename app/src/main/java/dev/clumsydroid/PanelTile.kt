package dev.clumsydroid

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings as SystemSettings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.clumsydroid.impair.Impairer

/**
 * Quick Settings tile: opens the floating panel over whatever app is on screen.
 * VPN off: opens clumsy-droid instead, where Start is. Panel not allowed yet: asks for it.
 */
class PanelTileService : TileService() {

    companion object {
        /** Re-reads running/paused into the tile, if the user has added it. */
        fun refresh(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, PanelTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    override fun onStartListening() {
        val tile = qsTile ?: return
        val running = ClumsyVpnService.running.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                !running -> "Off"
                Impairer.paused -> "Paused"
                else -> "Impairing"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        val intent = when {
            !ClumsyVpnService.running.value -> Intent(this, MainActivity::class.java)
            !SystemSettings.canDrawOverlays(this) ->
                Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_ASK_OVERLAY, true)
            else -> Intent(this, PanelActivity::class.java)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // The panel sits below the shade, so the shade must close; only an activity start can do that.
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}

/** Invisible trampoline: shows the panel and is gone at once. */
class PanelActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ClumsyVpnService.showPanel(this)
        finish()
        overridePendingTransition(0, 0)
    }
}
