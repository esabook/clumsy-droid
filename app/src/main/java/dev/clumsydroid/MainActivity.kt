package dev.clumsydroid

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color as AColor
import android.net.VpnService
import android.os.Bundle
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import dev.clumsydroid.ui.CaptureRow
import dev.clumsydroid.ui.CapturesPage
import dev.clumsydroid.ui.DarkHw
import dev.clumsydroid.ui.FilterPage
import dev.clumsydroid.ui.NetworkPage
import dev.clumsydroid.ui.Page
import dev.clumsydroid.ui.HwIcon
import dev.clumsydroid.ui.IconKey
import dev.clumsydroid.ui.LightHw
import dev.clumsydroid.ui.LocalHw
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Direction
import dev.clumsydroid.impair.Fn
import dev.clumsydroid.impair.Impairer
import dev.clumsydroid.ui.Hw
import dev.clumsydroid.ui.HwKey
import dev.clumsydroid.ui.HwPanel
import dev.clumsydroid.ui.Led
import dev.clumsydroid.ui.AppEntry
import dev.clumsydroid.ui.AppIcon
import dev.clumsydroid.ui.AppPickerScreen
import dev.clumsydroid.ui.networkApps
import androidx.compose.material3.HorizontalDivider
import dev.clumsydroid.ui.ValueField
import dev.clumsydroid.ui.ClumsyTheme
import dev.clumsydroid.ui.FunctionRack
import dev.clumsydroid.ui.FilterField
import dev.clumsydroid.ui.rememberCounters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The README on GitHub: the in-app help. */
const val HELP_URL = "https://github.com/esabook/clumsy-droid#readme"

class MainActivity : ComponentActivity() {
    companion object {
        /** From the notification when the floating panel is not allowed yet: ask for it. */
        const val EXTRA_ASK_OVERLAY = "ask_overlay"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        askOverlay(intent)
    }

    override fun onResume() {
        super.onResume()
        // The overlay permission may have just been granted: let the notification open the panel.
        ClumsyVpnService.refresh(this)
    }

    private fun askOverlay(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_ASK_OVERLAY, false) != true) return
        intent.removeExtra(EXTRA_ASK_OVERLAY)
        if (android.provider.Settings.canDrawOverlays(this)) return
        Toast.makeText(this, "Allow \"Display over other apps\" for the floating control panel", Toast.LENGTH_LONG).show()
        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askOverlay(intent)
        // Bar icons follow the system light/dark setting, like the palette below.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(AColor.TRANSPARENT, AColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AColor.TRANSPARENT, AColor.TRANSPARENT),
        )
        Settings.load(this)
        setContent {
            ClumsyTheme {
                Box(Modifier.fillMaxSize().background(Hw.Background)) { ClumsyScreen() }
            }
        }
    }
}

@Composable
private fun ClumsyScreen() {
    val context = LocalContext.current
    val running by ClumsyVpnService.running.collectAsState()
    // Both can also change from adb (see Control.kt), so the screen observes them.
    val cfg by Impairer.configFlow.collectAsState()
    val target by Settings.target.collectAsState()
    var apps by remember { mutableStateOf<List<AppEntry>?>(null) }
    var page by remember { mutableStateOf(Page.MAIN) }
    val paused by Impairer.pausedFlow.collectAsState()
    val (hits, packets) = rememberCounters(running)

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.Default) { networkApps(context) }
    }

    fun update(new: ClumsyConfig) = Settings.setConfig(context, new)

    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) ClumsyVpnService.start(context, target)
    }

    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    fun startVpn() {
        // The quick-control notification needs this from Android 13; the VPN runs either way.
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        val prepare = VpnService.prepare(context)
        if (prepare != null) vpnPermission.launch(prepare) else ClumsyVpnService.start(context, target)
    }

    // Export / import of the whole setup (NetworkPage).
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)!!.use { it.write(Settings.exportSetup().toByteArray()) }
            }.isSuccess
            Toast.makeText(context, if (ok) "Setup exported" else "Export failed", Toast.LENGTH_SHORT).show()
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }
                .getOrNull()
            val err = if (text == null) "could not read the file" else Settings.importSetup(context, text)
            if (err == null && running) ClumsyVpnService.start(context, Settings.target.value)
            Toast.makeText(context, err?.let { "Import failed: $it" } ?: "Setup imported", Toast.LENGTH_SHORT).show()
        }
    }

    val back = { page = Page.MAIN }
    when (page) {
        Page.TARGET -> {
            AppPickerScreen(apps, target, onPick = { pkg ->
                page = Page.MAIN
                Settings.setTarget(context, pkg)
                if (running) ClumsyVpnService.start(context, pkg) // reapplies the per-app route
            }, onClose = back)
            return
        }
        Page.FILTER -> { FilterPage(cfg.filter, { update(cfg.copy(filter = it)); page = Page.MAIN }, back); return }
        Page.NETWORK -> {
            NetworkPage(cfg, ::update, back,
                onExport = { exporter.launch("clumsy-setup.json") },
                onImport = { importer.launch(arrayOf("*/*")) })
            return
        }
        Page.CAPTURES -> { CapturesPage(back); return }
        Page.MAIN -> {}
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Header: title, status, power key.
        HwPanel(Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Clumsy", color = Hw.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (running && !paused) {
                                Led(true, size = 6.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                when {
                                    !running -> "IDLE"
                                    paused -> "PAUSED · IN ${packets.first} · OUT ${packets.second}"
                                    else -> "IN ${packets.first} · OUT ${packets.second}"
                                },
                                style = Hw.Label.copy(fontFamily = Hw.Mono),
                            )
                        }
                    }
                    IconKey(HwIcon.HELP, "Help: open the README on GitHub", false, {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(HELP_URL)))
                        } catch (_: android.content.ActivityNotFoundException) {
                            Toast.makeText(context, HELP_URL, Toast.LENGTH_LONG).show()
                        }
                    }, size = 36.dp)
                    Spacer(Modifier.width(8.dp))
                    HwKey(if (running) "STOP" else "START", running,
                        { if (running) ClumsyVpnService.stop(context) else startVpn() },
                        height = 36.dp, bold = true)
                }
                // Target: Android's stand-in for clumsy's WinDivert filter.
                TargetField(apps, target) { page = Page.TARGET }
                // Narrower still: one server, port or protocol of that app.
                FilterField(cfg, ::update, onPresets = { page = Page.FILTER })
                CaptureRow(running) { page = Page.CAPTURES }
            }
        }

        // Functions: one rack row each, in clumsy's order.
        HwPanel(Modifier.fillMaxWidth()) {
            FunctionRack(cfg, hits, ::update, onNetwork = { page = Page.NETWORK })
        }
    }
}

/** Shows the current target; opens the full-screen picker. */
@Composable
private fun TargetField(apps: List<AppEntry>?, target: String?, onOpen: () -> Unit) {
    val app = target?.let { t -> apps?.firstOrNull { it.pkg == t } }
    Column {
        Text("TARGET", style = Hw.Label)
        Spacer(Modifier.height(4.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .background(Hw.Field, RoundedCornerShape(8.dp))
                .clickable(onClick = onOpen)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (target != null) AppIcon(target, size = 26)
            Column(Modifier.weight(1f)) {
                Text(app?.label ?: target ?: "All apps", style = Hw.Value.copy(fontSize = 13.sp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (target != null) Text(target, style = Hw.Label.copy(fontFamily = Hw.Mono),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text("CHANGE", style = Hw.Label)
        }
    }
}
