package dev.clumsydroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.provider.Settings as SystemSettings
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.impair.ScenarioRunner
import dev.clumsydroid.usage.Usage
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.clumsydroid.ui.FloatingPanel
import dev.clumsydroid.ui.FloatingPill
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.clumsydroid.impair.Impairer
import dev.clumsydroid.impair.Report
import dev.clumsydroid.impair.ReportFiles
import dev.clumsydroid.impair.describe
import dev.clumsydroid.vpn.RustTunnel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet4Address
import java.net.Inet6Address

/**
 * The tunnel. All IPv4 and IPv6 traffic of the target app (or of every app but this one) goes
 * through the Rust engine ([RustTunnel]): the impairments, then its own TCP/UDP sockets.
 *
 * When the network under the tunnel has no IPv6, IPv6 is still routed in, and dropped, so it
 * cannot bypass the impairments; AAAA lookups then get empty answers (see net.rs in rust/clumsy-core), so
 * apps go straight to IPv4. That needs a DNS server reachable over IPv4: if the network has
 * neither IPv6 nor one, IPv6 is left outside the tunnel instead. The check follows the network
 * as it changes (Wi-Fi to mobile and back).
 *
 * While up it is a foreground service with an ongoing notification: quick PAUSE / RESUME and
 * STOP, and a tap opens the floating panel (see FloatingPanel) over the app under test.
 */
class ClumsyVpnService : VpnService() {

    companion object {
        private const val TAG = "ClumsyVpnService"
        private const val ACTION_START = "dev.clumsydroid.START"
        private const val ACTION_STOP = "dev.clumsydroid.STOP"
        private const val ACTION_PAUSE = "dev.clumsydroid.PAUSE"
        private const val ACTION_RESUME = "dev.clumsydroid.RESUME"
        private const val ACTION_PANEL = "dev.clumsydroid.PANEL"
        private const val ACTION_SHOW_PANEL = "dev.clumsydroid.SHOW_PANEL"
        private const val ACTION_REFRESH = "dev.clumsydroid.REFRESH"
        private const val CHANNEL = "status"
        private const val NOTIFICATION_ID = 1
        private const val EXTRA_PACKAGE = "package"

        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running

        @Volatile
        private var tunnel: RustTunnel? = null

        /** Resets every open connection of the target app, as when the device changes network. */
        fun cutAll(): Boolean = tunnel?.let { it.cutAll(); Report.mark("Cut all connections"); Usage.event("cut"); true } ?: false

        /** [targets] empty means every app except clumsy-droid. Call after VpnService.prepare(). */
        fun start(context: Context, targets: List<String>) {
            context.startService(
                Intent(context, ClumsyVpnService::class.java)
                    .setAction(ACTION_START)
                    .putStringArrayListExtra(EXTRA_PACKAGE, ArrayList(targets))
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ClumsyVpnService::class.java).setAction(ACTION_STOP))
        }

        /** Pause bypasses every function without dropping the tunnel or its connections. */
        fun setPaused(context: Context, paused: Boolean) {
            if (Impairer.paused != paused && paused) Usage.event("pause")
            Impairer.paused = paused
        }

        private val _appVisible = MutableStateFlow(false)
        /** Clumsy's own screen is in front: the pill hides, the app has the same keys. */
        val appVisible: StateFlow<Boolean> = _appVisible
        fun setAppVisible(visible: Boolean) { _appVisible.value = visible }

        /** Shows the floating panel (Quick Settings tile). */
        fun showPanel(context: Context) {
            if (_running.value) {
                context.startService(Intent(context, ClumsyVpnService::class.java).setAction(ACTION_SHOW_PANEL))
            }
        }

        /** Rebuilds the notification, e.g. after the overlay permission was granted. */
        fun refresh(context: Context) {
            if (_running.value) {
                context.startService(Intent(context, ClumsyVpnService::class.java).setAction(ACTION_REFRESH))
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var statusJob: kotlinx.coroutines.Job? = null
    private val panel by lazy {
        FloatingPanel(this,
            onConfig = { Settings.setConfig(this, it) },
            onPause = { Impairer.paused = it },
            onStop = { exit() })
    }

    private val pill by lazy {
        FloatingPill(this,
            onPause = { setPaused(this, it) },
            onExpand = { if (SystemSettings.canDrawOverlays(this)) panel.show() })
    }
    private var pillJob: kotlinx.coroutines.Job? = null

    private var tun: ParcelFileDescriptor? = null
    @Volatile
    private var thread: RustTunnel? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startTunnel(intent.getStringArrayListExtra(EXTRA_PACKAGE).orEmpty())
            ACTION_STOP -> exit()
            ACTION_PAUSE -> Impairer.paused = true
            ACTION_RESUME -> Impairer.paused = false
            ACTION_PANEL -> if (_running.value && SystemSettings.canDrawOverlays(this)) {
                if (panel.isShown) panel.hide() else panel.show()
            }
            ACTION_SHOW_PANEL -> if (_running.value && SystemSettings.canDrawOverlays(this)) panel.show()
            ACTION_REFRESH -> if (_running.value) notifyStatus()
        }
        return START_NOT_STICKY
    }

    private fun startTunnel(targets: List<String>) {
        // REC pressed before Start (or a restart for new targets) keeps recording.
        stopTunnel(keepCapture = true)
        Settings.load(this)
        val builder = Builder()
            .setSession("Clumsy")
            .setMtu(RustTunnel.MTU)
            .setBlocking(true)
            .addAddress("10.111.222.1", 32)
            .addRoute("0.0.0.0", 0)

        val ipv6 = underlyingHasIpv6()
        val dns = underlyingDns().filter { ipv6 || it is Inet4Address }
        if (dns.isNotEmpty() || ipv6) {
            dns.forEach { builder.addDnsServer(it) }
            builder.addAddress("fd00:111:222::1", 128).addRoute("::", 0)
        }

        if (targets.isEmpty()) {
            builder.addDisallowedApplication(packageName)
        } else {
            // An uninstalled app is skipped; with none left the tunnel would take every app.
            val added = targets.count { pkg ->
                runCatching { builder.addAllowedApplication(pkg) }.onFailure { Log.w(TAG, "skipping target $pkg", it) }.isSuccess
            }
            if (added == 0) {
                Log.e(TAG, "none of the targets is installed: $targets")
                return
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)

        val fd = builder.establish() ?: run {
            Log.e(TAG, "establish() returned null: VPN permission missing")
            return
        }
        tun = fd
        Impairer.resetCounters()
        Impairer.reseed(Impairer.newSeed())
        Report.start(reportMeta(targets))
        if (Settings.autoRecord.value && Capture.state.value == null) Capture.start(filesDir)
        Usage.start(targets)
        Usage.config(Impairer.config)
        dev.clumsydroid.impair.Hosts.clear()
        Log.i(TAG, "tunnel up, network IPv6: $ipv6")
        thread = try {
            RustTunnel(this).also { it.ipv6Upstream = ipv6; it.start(fd) }
        } catch (e: Throwable) { // also the native library failing to load
            Log.e(TAG, "engine failed to start", e)
            stopTunnel()
            return
        }
        watchNetwork()
        tunnel = thread
        ScenarioRunner.onCut = { cutAll() }
        Impairer.paused = false
        _running.value = true
        goForeground()
        watchPill()
    }

    /** The pill shows over other apps: not over Clumsy itself, and not while the panel is open. */
    private fun watchPill() {
        pillJob?.cancel()
        pillJob = scope.launch {
            combine(appVisible, panel.shown, _running) { app, open, run -> run && !app && !open }
                .collect { want ->
                    if (want && SystemSettings.canDrawOverlays(this@ClumsyVpnService)) pill.show() else pill.hide()
                }
        }
    }

    private fun exit() {
        if (panel.isShown) panel.hide()
        stopTunnel()
        PanelTileService.refresh(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Running status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Clumsy is impairing traffic; quick pause and stop."
                setShowBadge(false)
            })
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        // Keep the notification in step with the functions, pause and target, whoever changes them.
        statusJob?.cancel()
        statusJob = scope.launch {
            combine(Impairer.configFlow, Impairer.pausedFlow, Settings.targets, ScenarioRunner.state,
                Capture.state.map { it?.file }.distinctUntilChanged()) { _, _, _, _, _ -> }
                .collect {
                    if (_running.value) notifyStatus()
                    Usage.config(Impairer.config)
                    PanelTileService.refresh(this@ClumsyVpnService)
                }
        }
    }

    private fun notifyStatus() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val cfg = Impairer.config
        val paused = Impairer.paused
        val names = Settings.targets.value.map { pkg ->
            try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
            catch (_: Exception) { pkg }
        }
        val target = when {
            names.isEmpty() -> "All apps"
            names.size <= 2 -> names.joinToString(", ")
            else -> "${names[0]}, ${names[1]} +${names.size - 2}"
        }
        val active = cfg.describe()
        val scope = if (cfg.filter.isEmpty()) "" else "\nFilter: ${cfg.filter}"
        val scenario = ScenarioRunner.state.value
        val rec = if (Capture.state.value != null) " · ● REC" else ""

        fun service(action: String, code: Int) = PendingIntent.getService(this, code,
            Intent(this, ClumsyVpnService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        // Tap: the floating panel when allowed, otherwise the app (which asks for the permission).
        val tap = if (SystemSettings.canDrawOverlays(this)) service(ACTION_PANEL, 1)
        else PendingIntent.getActivity(this, 2,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_ASK_OVERLAY, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle((if (paused) "Paused · $target" else "Impairing · $target") + rec)
            .setContentText(when {
                paused -> "Traffic passes untouched"
                scenario != null -> scenarioLine(scenario)
                else -> active
            })
            .setStyle(Notification.BigTextStyle().bigText(when {
                paused -> "Traffic passes untouched\n$active"
                scenario != null -> scenarioLine(scenario) + (scenario.next?.let { "\nNext: $it" } ?: "") + "\nAfterwards: $active"
                else -> active
            } + scope))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(tap)
            .addAction(Notification.Action.Builder(null,
                if (paused) "Resume" else "Pause",
                service(if (paused) ACTION_RESUME else ACTION_PAUSE, 3)).build())
            .addAction(Notification.Action.Builder(null, "Stop", service(ACTION_STOP, 4)).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    private fun stopTunnel(keepCapture: Boolean = false) {
        // The engine first: its last counts go into the report and the usage summary. It also
        // flushes and closes a recording's file; with keepCapture the next engine appends.
        tunnel = null
        thread?.shutdown()
        thread = null
        Report.stop()?.let { if (Settings.saveReports.value) ReportFiles.saveAsync(filesDir, it) }
        Usage.stop(usageMeta())?.let { summary ->
            val dir = filesDir
            Thread({ Usage.enqueue(dir, summary); Usage.flush(dir) }, "usage-send").apply { isDaemon = true }.start()
        }
        unwatchNetwork()
        ScenarioRunner.cancel()
        if (!keepCapture) Capture.stop()
        pillJob?.cancel(); pillJob = null
        pill.hide()
        try {
            tun?.close()
        } catch (_: Exception) {
        }
        tun = null
        _running.value = false
    }

    private fun reportMeta(targets: List<String>) = Report.Meta(
        startedAt = System.currentTimeMillis(),
        targets = targets.map { pkg ->
            val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
            catch (_: Exception) { pkg }
            label to pkg
        },
        device = listOf(Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL).distinct().joinToString(" "),
        android = Build.VERSION.RELEASE,
        appVersion = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" },
        seed = Impairer.seed,
    )

    private fun underlyingDns(): List<java.net.InetAddress> {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            val network = cm.activeNetwork ?: return emptyList()
            cm.getLinkProperties(network)?.dnsServers.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "cannot read the network's DNS servers", e)
            emptyList()
        }
    }

    /** Whether the network under the tunnel can reach IPv6 hosts. */
    private fun underlyingHasIpv6(): Boolean = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm?.let(::underlyingNetwork)?.let { cm.getLinkProperties(it) }?.let(::hasIpv6) ?: false
    } catch (e: Exception) {
        Log.w(TAG, "cannot read the network; treating it as IPv4 only", e)
        false
    }

    private fun hasIpv6(lp: LinkProperties): Boolean =
        lp.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address } &&
            lp.linkAddresses.any {
                val a = it.address
                // a global address: not link-local, site-local (fec0::/10, as on the emulator),
                // loopback or unique local (fc00::/7)
                a is Inet6Address && !a.isLinkLocalAddress && !a.isSiteLocalAddress && !a.isLoopbackAddress &&
                    (a.address[0].toInt() and 0xFE) != 0xFC
            }

    /** The active network if it is not a VPN (before the tunnel is up, or for this app, outside it). */
    private fun underlyingNetwork(cm: ConnectivityManager): Network? = cm.activeNetwork?.takeUnless {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != false
    } ?: cm.allNetworks.firstOrNull {
        val caps = cm.getNetworkCapabilities(it)
        caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Keeps the tunnel's idea of IPv6 in step with the network as it changes. */
    private fun watchNetwork() {
        unwatchNetwork()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        fun refresh() {
            val v6 = underlyingHasIpv6()
            thread?.let { if (it.ipv6Upstream != v6) { it.ipv6Upstream = v6; Log.i(TAG, "network IPv6: $v6") } }
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = refresh()
        }
        // physical networks only: the tunnel's own network is a VPN
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "cannot watch the network", e)
        }
    }

    private fun unwatchNetwork() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    override fun onRevoke() = exit()

    override fun onDestroy() {
        if (panel.isShown) panel.hide()
        scope.cancel()
        stopTunnel()
        Impairer.paused = false
        super.onDestroy()
    }

    /** "Commute 2/3: 4G 20s (1/4)" for the notification; refreshed on every step, pause and resume. */
    private fun scenarioLine(s: ScenarioRunner.State): String =
        "${s.name}" + (if (s.loops > 1) " ${s.loop + 1}/${s.loops}" else "") +
            ": ${s.step} (${s.index + 1}/${s.total})" + (if (s.paused) " · paused" else "")

    private fun usageMeta() = Usage.Meta(
        appVersion = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" },
        appCode = BuildConfig.VERSION_CODE, sdk = Build.VERSION.SDK_INT,
        device = "${Build.MANUFACTURER} ${Build.MODEL}",
    )
}
