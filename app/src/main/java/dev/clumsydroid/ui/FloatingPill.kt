package dev.clumsydroid.ui

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.clumsydroid.impair.Impairer

/**
 * A small pill over other apps while the VPN runs: pause / resume, and a key that opens the
 * floating panel. Drag it anywhere; it keeps its place until the VPN stops. Needs "Display over
 * other apps", like the panel.
 */
class FloatingPill(
    private val context: Context,
    private val onPause: (Boolean) -> Unit,
    private val onExpand: () -> Unit,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private var root: FrameLayout? = null
    private var owner: OverlayOwner? = null
    private var x = -1
    private var y = -1

    val isShown get() = root != null

    fun show() {
        if (root != null) return
        val metrics = context.resources.displayMetrics
        val density = metrics.density
        // First time: the right edge, a third of the way down.
        if (x < 0) x = metrics.widthPixels - (64 * density).toInt()
        if (y < 0) y = (metrics.heightPixels * 0.35f).toInt()
        // The screen may have turned since: keep the pill on it.
        x = x.coerceIn(0, (metrics.widthPixels - (56 * density).toInt()).coerceAtLeast(0))
        y = y.coerceIn(0, (metrics.heightPixels - (100 * density).toInt()).coerceAtLeast(0))
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = this@FloatingPill.x
            y = this@FloatingPill.y
        }
        val o = OverlayOwner()
        val frame = DragFrame(context) { dx, dy ->
            val w = root?.width ?: 0
            val h = root?.height ?: 0
            params.x = (params.x + dx).coerceIn(0, (metrics.widthPixels - w).coerceAtLeast(0))
            params.y = (params.y + dy).coerceIn(0, (metrics.heightPixels - h).coerceAtLeast(0))
            this.x = params.x
            this.y = params.y
            root?.let { wm.updateViewLayout(it, params) }
        }
        val compose = ComposeView(context)
        frame.setViewTreeLifecycleOwner(o)
        frame.setViewTreeSavedStateRegistryOwner(o)
        frame.addView(compose)
        compose.setContent {
            ClumsyTheme {
                Pill(onPause, onExpand)
            }
        }
        o.start()
        // The overlay permission can be taken away between the check and here.
        try {
            wm.addView(frame, params)
        } catch (e: RuntimeException) {
            o.stop()
            return
        }
        root = frame
        owner = o
    }

    fun hide() {
        val r = root ?: return
        root = null
        owner?.stop()
        owner = null
        runCatching { wm.removeView(r) }
    }
}

/**
 * Moves the window with the finger. Works on screen coordinates (the window moves under the
 * finger, so its own coordinates would fight back), and only past the touch slop: a tap still
 * reaches the keys.
 */
private class DragFrame(context: Context, val onMove: (Int, Int) -> Unit) : FrameLayout(context) {
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; lastX = downX; lastY = downY; dragging = false
            }
            android.view.MotionEvent.ACTION_MOVE -> if (!dragging &&
                (kotlin.math.abs(ev.rawX - downX) > slop || kotlin.math.abs(ev.rawY - downY) > slop)) {
                dragging = true
                lastX = ev.rawX; lastY = ev.rawY
            }
        }
        return dragging
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_MOVE -> if (dragging) {
                onMove((ev.rawX - lastX).toInt(), (ev.rawY - lastY).toInt())
                lastX += (ev.rawX - lastX).toInt()
                lastY += (ev.rawY - lastY).toInt()
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }
}

@Composable
private fun Pill(onPause: (Boolean) -> Unit, onExpand: () -> Unit) {
    val paused by Impairer.pausedFlow.collectAsState()
    val shape = RoundedCornerShape(22.dp)
    val p = LocalHw.current
    Column(
        Modifier
            .padding(6.dp)
            .shadow(8.dp, shape)
            .background(Hw.Panel, shape)
            .border(1.dp, if (paused) Hw.PanelEdge else p.accent, shape)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PillKey(if (paused) "Resume" else "Pause", { onPause(!paused) }) {
            HwGlyph(if (paused) HwIcon.PLAY else HwIcon.PAUSE, if (paused) p.accent else Hw.Text, 14.dp)
        }
        PillKey("Open the Clumsy panel", onExpand) { HwGlyph(HwIcon.EXPAND, Hw.Text, 18.dp) }
    }
}

@Composable
private fun PillKey(label: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { icon() }
}
