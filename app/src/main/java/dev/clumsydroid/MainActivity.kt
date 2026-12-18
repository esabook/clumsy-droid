package dev.clumsydroid

import android.app.Activity
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.saveable.rememberSaveable
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.ui.NavBar
import dev.clumsydroid.ui.NavBarHeight
import dev.clumsydroid.ui.NavBarScroll
import dev.clumsydroid.ui.LocalNavBarInset
import dev.clumsydroid.ui.LocalNavBarScroll
import dev.clumsydroid.ui.ReportToNavBar
import dev.clumsydroid.ui.LocalTabActive
import dev.clumsydroid.ui.keptTab
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.delay
import dev.clumsydroid.ui.glassSource
import dev.clumsydroid.ui.rememberGlassBackdrop
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import dev.clumsydroid.ui.Tab
import dev.clumsydroid.ui.ToastType
import dev.clumsydroid.ui.TopToast
import dev.clumsydroid.ui.TopToastHost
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
import androidx.compose.foundation.layout.isImeVisible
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

/** The manual on GitHub: the in-app help. */
const val HELP_URL = "https://github.com/esabook/clumsy-droid/blob/main/docs/manual.md"

class MainActivity : ComponentActivity() {
    companion object {
        /** From the notification when the floating panel is not allowed yet: ask for it. */
        const val EXTRA_ASK_OVERLAY = "ask_overlay"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        askOverlay(intent)
    }

    override fun onStart() {
        super.onStart()
        ClumsyVpnService.setAppVisible(true)
    }

    override fun onStop() {
        ClumsyVpnService.setAppVisible(false)
        super.onStop()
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
        dev.clumsydroid.usage.Usage.flushAsync(filesDir) // anything a lost connection kept back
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
    val targets by Settings.targets.collectAsState()
    var apps by remember { mutableStateOf<List<AppEntry>?>(null) }
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var page by rememberSaveable { mutableStateOf(Page.MAIN) }  // a full-screen sub-page over the tabs
    val paused by Impairer.pausedFlow.collectAsState()
    // Only whether it records: the counters change often and are read where they are shown.
    val recording by remember { Capture.state.map { it != null }.distinctUntilChanged() }.collectAsState(false)
    val (hits, packets) = rememberCounters(running)

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.Default) { networkApps(context) }
    }
    val usage by dev.clumsydroid.usage.Usage.consent.collectAsState()
    if (dev.clumsydroid.usage.Usage.available && usage == null) {
        dev.clumsydroid.ui.UsageConsentDialog { yes -> Settings.setUsage(context, yes) }
    }

    fun update(new: ClumsyConfig) = Settings.setConfig(context, new)

    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) ClumsyVpnService.start(context, Settings.targets.value)
    }

    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    fun startVpn() {
        // The quick-control notification needs this from Android 13; the VPN runs either way.
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        val prepare = VpnService.prepare(context)
        if (prepare != null) vpnPermission.launch(prepare) else ClumsyVpnService.start(context, Settings.targets.value)
    }

    // Export / import of the whole setup (Profiles tab).
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)!!.use { it.write(Settings.exportSetup().toByteArray()) }
            }.isSuccess
            if (ok) TopToast.show("Setup exported", ToastType.SUCCESS) else TopToast.show("Export failed", ToastType.ERROR)
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }
                .getOrNull()
            val err = if (text == null) "could not read the file" else Settings.importSetup(context, text)
            if (err == null && running) ClumsyVpnService.start(context, Settings.targets.value)
            if (err == null) TopToast.show("Setup imported", ToastType.SUCCESS)
            else TopToast.show("Import failed: $err", ToastType.ERROR)
        }
    }

    Box(Modifier.fillMaxSize()) {
        val back = { page = Page.MAIN }
        when (page) {
            Page.TARGET -> AppPickerScreen(apps, targets, onDone = { picked ->
                page = Page.MAIN
                if (picked != targets) {
                    Settings.setTargets(context, picked)
                    if (running) ClumsyVpnService.start(context, picked) // reapplies the per-app route
                }
            })
            Page.FILTER -> FilterPage(cfg.filter, { update(cfg.copy(filter = it)); page = Page.MAIN }, back)
            // Older routes, now tabs.
            Page.NETWORK, Page.CAPTURES, Page.MAIN -> Box(Modifier.fillMaxSize()) {
                // The system back from another tab goes home first.
                BackHandler(enabled = tab != Tab.HOME) { tab = Tab.HOME }
                // The keyboard takes the bottom; the tabs would only squeeze the page in between.
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                val ime = WindowInsets.isImeVisible
                // The bar floats over a tab that scrolls, so the tab runs under it and ends above it.
                val navScroll = remember { NavBarScroll() }
                val floating by remember { derivedStateOf { navScroll.floating } }
                val backdrop = rememberGlassBackdrop()
                val inset = if (ime) 0.dp
                else NavBarHeight + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                CompositionLocalProvider(LocalNavBarInset provides inset, LocalNavBarScroll provides navScroll) {
                    Box(Modifier.fillMaxSize().background(Hw.Background).glassSource(backdrop)) {
                        // Each tab is built once and kept: switching then rebuilds nothing, so the
                        // bar's animation never waits on a page, and each tab keeps its scroll.
                        // The others are built one by one once the app has settled.
                        val built = remember { mutableStateListOf(tab) }
                        LaunchedEffect(tab) { if (tab !in built) built += tab }
                        LaunchedEffect(Unit) {
                            for (t in Tab.entries) {
                                delay(700)
                                if (t !in built) built += t
                            }
                        }
                        for (t in Tab.entries) {
                            val active = t == tab
                            if (t !in built && !active) continue
                            key(t) {
                                Box(Modifier.fillMaxSize().keptTab(active)) {
                                    CompositionLocalProvider(LocalTabActive provides active) {
                                        when (t) {
                                            Tab.HOME -> HomeTab(
                                                running, paused, packets, apps, targets, cfg, hits, ::update,
                                                onStartStop = { if (running) ClumsyVpnService.stop(context) else startVpn() },
                                                onTargets = { page = Page.TARGET },
                                                onFilterPresets = { page = Page.FILTER },
                                                onCaptures = { tab = Tab.TRAFFIC },
                                                onNetwork = { tab = Tab.PROFILES },
                                            )
                                            Tab.TRAFFIC -> CapturesPage(onBack = null)
                                            Tab.PROFILES -> NetworkPage(cfg, ::update, onBack = null,
                                                onExport = { exporter.launch("clumsy-setup.json") },
                                                onImport = { importer.launch(arrayOf("*/*")) })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (!ime) NavBar(tab, { tab = it }, running = running, recording = recording, floating = floating,
                    modifier = Modifier.align(Alignment.BottomCenter), backdrop = backdrop)
            }
        }
        TopToastHost()
    }
}

/** The controls: header with START / STOP, targets, filter and capture, then the function rack. */
@Composable
private fun HomeTab(
    running: Boolean,
    paused: Boolean,
    packets: Pair<Long, Long>,
    apps: List<AppEntry>?,
    targets: List<String>,
    cfg: ClumsyConfig,
    hits: List<Long>,
    update: (ClumsyConfig) -> Unit,
    onStartStop: () -> Unit,
    onTargets: () -> Unit,
    onFilterPresets: () -> Unit,
    onCaptures: () -> Unit,
    onNetwork: () -> Unit,
) {
    val scroll = rememberScrollState()
    ReportToNavBar(scroll)
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .imePadding()
            .verticalScroll(scroll)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .padding(bottom = LocalNavBarInset.current),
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
                                style = Hw.Counter,
                            )
                        }
                    }
                    val context = LocalContext.current
                    IconKey(HwIcon.HELP, "Help: open the manual on GitHub", false, {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(HELP_URL)))
                        } catch (_: android.content.ActivityNotFoundException) {
                            TopToast.show(HELP_URL, ToastType.INFO)
                        }
                    }, size = 36.dp)
                    Spacer(Modifier.width(8.dp))
                    HwKey(if (running) "STOP" else "START", running, onStartStop, height = 36.dp, bold = true)
                }
                // Targets: Android's stand-in for clumsy's WinDivert filter.
                TargetField(apps, targets, onTargets)
                // Narrower still: one server, port or protocol of those apps.
                FilterField(cfg, update, onPresets = onFilterPresets)
                CaptureRow(running, onCaptures)
            }
        }

        // Functions: one rack row each, in clumsy's order.
        HwPanel(Modifier.fillMaxWidth()) {
            FunctionRack(cfg, hits, update, onNetwork = onNetwork)
        }
    }
}

/** Shows the current targets; opens the full-screen picker. */
@Composable
private fun TargetField(apps: List<AppEntry>?, targets: List<String>, onOpen: () -> Unit) {
    fun label(pkg: String) = apps?.firstOrNull { it.pkg == pkg }?.label ?: pkg
    Column {
        Text(if (targets.size > 1) "TARGETS · ${targets.size}" else "TARGET", style = Hw.Label)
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
            if (targets.isNotEmpty()) {
                // Overlapping icons, like a stack of cards.
                val icon = if (targets.size == 1) 26 else 22
                Box(Modifier.width((icon + (targets.size - 1) * 9).dp).height(icon.dp)) {
                    targets.forEachIndexed { i, pkg ->
                        Box(Modifier.offset(x = (i * 9).dp)) { AppIcon(pkg, size = icon) }
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                when (targets.size) {
                    0 -> Text("All apps", style = Hw.Value.copy(fontSize = 13.sp))
                    1 -> {
                        Text(label(targets[0]), style = Hw.Value.copy(fontSize = 13.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(targets[0], style = Hw.Label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    // The names when they fit on one line, else just how many.
                    else -> {
                        var tooLong by remember(targets, apps) { mutableStateOf(false) }
                        Text(if (tooLong) "${targets.size} apps" else targets.joinToString(", ") { label(it) },
                            style = Hw.Value.copy(fontSize = 13.sp), maxLines = 1, softWrap = false,
                            onTextLayout = { if (it.hasVisualOverflow) tooLong = true })
                    }
                }
            }
            Text("CHANGE", style = Hw.Label)
        }
    }
}
