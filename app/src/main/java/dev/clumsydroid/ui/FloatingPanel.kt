package dev.clumsydroid.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Impairer

/**
 * Quick-control panel floating over the app under test, like the volume panel: it never takes
 * the screen, so the app keeps running (no onPause) and touches outside go straight to it, which
 * also closes the panel. Needs "Display over other apps" (SYSTEM_ALERT_WINDOW).
 */
class FloatingPanel(
    private val context: Context,
    private val onConfig: (ClumsyConfig) -> Unit,
    private val onPause: (Boolean) -> Unit,
    private val onStop: () -> Unit,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private var root: Root? = null

    val isShown get() = root != null
    private val _shown = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Whether the panel is on screen, for the pill to step aside. */
    val shown: kotlinx.coroutines.flow.StateFlow<Boolean> = _shown

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (root != null) return
        dev.clumsydroid.usage.Usage.event("panel")
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            windowAnimations = android.R.style.Animation_Dialog
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val r = Root(context, params)
        r.compose.setContent {
            ClumsyTheme {
                CompositionLocalProvider(LocalKeyFocus provides r::setKeyFocus) {
                    PanelContent(onConfig, onPause, onStop, onClose = ::hide)
                }
            }
        }
        r.owner.start()
        // The overlay permission can be taken away between the check and here.
        try {
            wm.addView(r, params)
        } catch (e: RuntimeException) {
            r.owner.stop()
            return
        }
        root = r
        _shown.value = true
    }

    fun hide() {
        val r = root ?: return
        root = null
        _shown.value = false
        r.owner.stop()
        wm.removeView(r)
    }

    private inner class Root(context: Context, val params: WindowManager.LayoutParams) : FrameLayout(context) {
        val owner = OverlayOwner()
        val compose = ComposeView(context)

        init {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            addView(compose)
        }

        /** Focusable only while a value is being typed, so the keyboard can open. */
        fun setKeyFocus(on: Boolean) {
            if (root !== this) return
            val nf = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            val flags = if (on) params.flags and nf.inv() else params.flags or nf
            if (flags == params.flags) return
            params.flags = flags
            wm.updateViewLayout(this, params)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) { post { hide() }; return true }
            return super.dispatchTouchEvent(ev)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                hide(); return true
            }
            return super.dispatchKeyEvent(event)
        }
    }
}

/** What ComposeView needs from a host that is not an activity. */
internal class OverlayOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this).apply { performRestore(null) }
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
    fun start() { registry.currentState = Lifecycle.State.RESUMED }
    fun stop() { registry.currentState = Lifecycle.State.DESTROYED }
}

@Composable
private fun PanelContent(
    onConfig: (ClumsyConfig) -> Unit,
    onPause: (Boolean) -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
) {
    val cfg by Impairer.configFlow.collectAsState()
    val paused by Impairer.pausedFlow.collectAsState()
    val (hits, packets) = rememberCounters(true)
    val shape = RoundedCornerShape(16.dp)
    var armed by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableStateOf(Page.MAIN) }
    val running by dev.clumsydroid.ClumsyVpnService.running.collectAsState()
    Column(
        Modifier
            .padding(horizontal = 8.dp, vertical = 28.dp)
            .shadow(16.dp, shape)
            .background(Hw.Panel, shape)
            .border(1.dp, Hw.PanelEdge, shape)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Clumsy", color = Hw.Text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Led(!paused, size = 6.dp)
                    if (!paused) Spacer(Modifier.width(6.dp))
                    Text(
                        if (paused) "PAUSED · passthrough" else "IN ${packets.first} · OUT ${packets.second}",
                        style = Hw.Counter,
                    )
                }
            }
            // Icons only; a first tap shows what the key does, a second tap does it.
            fun arm(key: String) = { on: Boolean -> armed = if (on) key else if (armed == key) null else armed }
            ConfirmKey(if (paused) HwIcon.PLAY else HwIcon.PAUSE, if (paused) "RESUME" else "PAUSE",
                armed == "pause", arm("pause"), { onPause(!paused) })
            ConfirmKey(HwIcon.STOP, "STOP VPN", armed == "stop", arm("stop"), onStop, danger = true)
            ConfirmKey(HwIcon.CLOSE, "DISMISS", armed == "close", arm("close"), onClose)
        }
        val back = { page = Page.MAIN }
        when (page) {
            Page.FILTER -> FilterPage(cfg.filter, { onConfig(cfg.copy(filter = it)); back() }, back, embedded = true)
            Page.NETWORK -> NetworkPage(cfg, onConfig, back, embedded = true)
            Page.CAPTURES -> CapturesPage(back, embedded = true)
            Page.MAIN, Page.TARGET, Page.ABOUT -> {
                FilterField(cfg, onConfig, onPresets = { page = Page.FILTER }, label = null)
                CaptureRow(running) { page = Page.CAPTURES }
                HorizontalDivider(color = Hw.Divider, thickness = 1.dp)
                Column(Modifier.fillMaxWidth().heightIn(max = 430.dp).verticalScroll(rememberScrollState())) {
                    FunctionRack(cfg, hits, onConfig, onNetwork = { page = Page.NETWORK }, gap = 7)
                }
            }
        }
    }
}
