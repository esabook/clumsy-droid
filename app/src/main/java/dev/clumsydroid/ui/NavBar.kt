package dev.clumsydroid.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.compositionLocalOf
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.DisposableEffect
import kotlin.math.ceil
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.clumsydroid.R

/** The app's sections, in the bottom bar's order. */
enum class Tab(val label: String) {
    HOME("Clumsy"),
    TRAFFIC("Traffic: packet captures"),
    PROFILES("Profiles: network presets, saved profiles and scenarios"),
}

/**
 * Space the floating bar takes at the bottom of a tab, for the tab's scrolling content to end
 * above it. Zero while the keyboard hides the bar.
 */
val LocalNavBarInset = staticCompositionLocalOf { 0.dp }

/** The bar's height above the system navigation bar, floating margin included. */
val NavBarHeight = 66.dp

/**
 * Which tab content is under the bar. The bar floats while that content is longer than the
 * screen, so it scrolls behind the glass, and docks when it all fits.
 */
class NavBarScroll {
    internal var state by mutableStateOf<ScrollState?>(null)
    val floating: Boolean get() = (state?.maxValue ?: 0) > 0
}

val LocalNavBarScroll = staticCompositionLocalOf<NavBarScroll?> { null }

/** Whether this tab is the one on screen. Tabs stay composed while hidden, to switch at once. */
val LocalTabActive = compositionLocalOf { true }

/** Lets the bar above a tab know whether the tab's content scrolls, while that tab shows. */
@Composable
fun ReportToNavBar(scroll: ScrollState) {
    val nav = LocalNavBarScroll.current ?: return
    val active = LocalTabActive.current
    DisposableEffect(nav, scroll, active) {
        if (active) nav.state = scroll
        onDispose { if (nav.state === scroll) nav.state = null }
    }
}

/**
 * Keeps a hidden tab composed and measured, but neither placed nor drawn: it takes no touches
 * and no draw time, and comes back on screen without being built again.
 */
fun Modifier.keptTab(active: Boolean): Modifier = layout { m, c ->
    val p = m.measure(c)
    layout(p.width, p.height) { if (active) p.place(0, 0) }
}

private val ItemWidth = 64.dp
private val ItemHeight = 44.dp

/**
 * Bottom bar after the Claude app's: icons only, the current one on a pill. A dot marks a
 * running VPN (Clumsy) and a recording in progress (Traffic). Docked at the top of a page;
 * once the page scrolls it lifts off into a floating pill. The pill slides between tabs on a
 * spring, stretching with its speed, and the new icon and the pill pulse on arrival.
 */
/**
 * What the floating bar shows through its glass: the tab content, recorded into a layer as it
 * draws. The bar redraws a blurred, more saturated piece of it, the way iOS's Liquid Glass and
 * HyperOS's soft glass do.
 */
class GlassBackdrop internal constructor(internal val layer: GraphicsLayer) {
    internal var origin by mutableStateOf(Offset.Zero)
}

@Composable
fun rememberGlassBackdrop(): GlassBackdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassBackdrop(layer) }
}

/** Draws this content as usual and also records it for [NavBar]'s glass. */
fun Modifier.glassSource(backdrop: GlassBackdrop): Modifier = this
    .onGloballyPositioned { backdrop.origin = it.positionInRoot() }
    .drawWithContent {
        backdrop.layer.record { this@drawWithContent.drawContent() }
        drawLayer(backdrop.layer)
    }

/** Real backdrop blur needs RenderEffect, Android 12 on; older ones get a frosted tint. */
private val BlurWorks = Build.VERSION.SDK_INT >= 31
private const val BlurScale = 4f

@RequiresApi(31)
private fun glassEffect(radiusPx: Float): androidx.compose.ui.graphics.RenderEffect {
    val sat = ColorMatrix().apply { setSaturation(1.7f) }
    return android.graphics.RenderEffect.createChainEffect(
        android.graphics.RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(sat)),
        android.graphics.RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP),
    ).asComposeRenderEffect()
}

@Composable
fun NavBar(
    tab: Tab,
    onTab: (Tab) -> Unit,
    running: Boolean,
    recording: Boolean,
    floating: Boolean,
    modifier: Modifier = Modifier,
    backdrop: GlassBackdrop? = null,
) {
    val bounce = animateFloatAsState(
        if (floating) 1f else 0f,
        spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow),
        label = "float",
    )
    // The spring overshoots a little past both ends; padding and corners must stay in 0..1.
    // Read only in layout and draw, so the lift-off animates without recomposing the bar.
    val f = { bounce.value.coerceIn(0f, 1f) }
    val dark = LocalHw.current.isDark
    val bg = Hw.Background
    // Glass tint over the blur: dark smoke or milky white. Thicker where nothing blurs.
    val tint = if (dark) Color(0xFF1C2029).copy(alpha = if (BlurWorks && backdrop != null) 0.52f else 0.9f)
    else Color(0xFFF3F5F9).copy(alpha = if (BlurWorks && backdrop != null) 0.62f else 0.9f)
    val shine = Color.White.copy(alpha = if (dark) 0.10f else 0.45f)
    val rimTop = Color.White.copy(alpha = if (dark) 0.28f else 0.85f)
    val rimBottom = Color.White.copy(alpha = if (dark) 0.05f else 0.25f)
    // Edge band and hairline: a grey rim on light glass, a deeper shade on dark glass.
    val edgeBand = if (dark) Color.Black.copy(alpha = 0.35f) else Color(0xFF3A4252).copy(alpha = 0.10f)
    val hairline = if (dark) Color.Black.copy(alpha = 0.55f) else Color(0xFF0A0D12).copy(alpha = 0.16f)

    val density = LocalDensity.current
    val blur = rememberGraphicsLayer()
    LaunchedEffect(blur) {
        if (BlurWorks) blur.renderEffect = glassEffect(with(density) { 26.dp.toPx() } / BlurScale)
    }
    var origin by remember { mutableStateOf(Offset.Zero) }

    Box(modifier.fillMaxWidth()) {
        // Docked: an opaque strip down to the screen edge. It fades as the bar lifts off.
        Box(Modifier.matchParentSize().graphicsLayer { alpha = 1f - f() }.background(bg))
        Box(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .liftPadding(f, 0.dp, 18.dp, bottom = 10.dp)
                .onGloballyPositioned { origin = it.positionInRoot() }
                .graphicsLayer {
                    val t = f()
                    shadowElevation = 10.dp.toPx() * t
                    ambientShadowColor = Color.Black.copy(alpha = 0.18f)
                    spotShadowColor = Color.Black.copy(alpha = 0.28f)
                    shape = RoundedCornerShape(30.dp * t)
                    clip = true
                }
                .drawWithContent {
                    val glass = f()
                    if (glass > 0.005f) {
                        if (BlurWorks && backdrop != null) {
                            val d = backdrop.origin - origin
                            // Blurred at a quarter size and drawn back up: a blur shows no detail
                            // anyway, and it is 16 times fewer pixels to draw and blur each frame.
                            val k = 1f / BlurScale
                            blur.record(IntSize(ceil(size.width * k).toInt(), ceil(size.height * k).toInt())) {
                                scale(k, k, pivot = Offset.Zero) { translate(d.x, d.y) { drawLayer(backdrop.layer) } }
                            }
                            blur.alpha = glass
                            scale(BlurScale, BlurScale, pivot = Offset.Zero) { drawLayer(blur) }
                        }
                        drawRect(tint.copy(alpha = tint.alpha * glass))
                        // specular sheen across the top half, light caught by the glass
                        drawRect(
                            Brush.verticalGradient(
                                0f to shine.copy(alpha = shine.alpha * glass), 0.55f to Color.Transparent,
                            ),
                        )
                        // The glass edge, so the bar stays apart from white content behind it:
                        // a band that darkens toward the edge, the way thick glass bends light
                        // at its rim, then a dark hairline outside and a lit line just inside.
                        val r = 30.dp.toPx() * glass
                        val step = 1.5.dp.toPx()
                        val bands = 6
                        for (i in 0 until bands) {
                            val inset = step * i + step / 2
                            val a = edgeBand.alpha * glass * (1f - i / bands.toFloat()).let { it * it }
                            drawRoundRect(
                                edgeBand.copy(alpha = a),
                                topLeft = Offset(inset, inset), size = Size(size.width - 2 * inset, size.height - 2 * inset),
                                cornerRadius = CornerRadius((r - inset).coerceAtLeast(0f)), style = Stroke(step),
                            )
                        }
                        val hair = 1.dp.toPx()
                        drawRoundRect(
                            hairline.copy(alpha = hairline.alpha * glass),
                            topLeft = Offset(hair / 2, hair / 2), size = Size(size.width - hair, size.height - hair),
                            cornerRadius = CornerRadius((r - hair / 2).coerceAtLeast(0f)), style = Stroke(hair),
                        )
                        // lit inner line: bright on top, fading down, like an edge catching the light
                        val lit = 1.2.dp.toPx()
                        val li = hair + lit / 2
                        drawRoundRect(
                            Brush.verticalGradient(
                                listOf(rimTop.copy(alpha = rimTop.alpha * glass), rimBottom.copy(alpha = rimBottom.alpha * glass)),
                            ),
                            topLeft = Offset(li, li), size = Size(size.width - 2 * li, size.height - 2 * li),
                            cornerRadius = CornerRadius((r - li).coerceAtLeast(0f)), style = Stroke(lit),
                        )
                    }
                    drawContent()
                }
                .liftPadding(f, 20.dp, 6.dp)
                .padding(vertical = 6.dp),
        ) {
            TabStrip(tab, onTab, running, recording)
        }
    }
}

/** Side padding going from [from] to [to], and [bottom] growing in, as [f] goes 0 to 1. */
private fun Modifier.liftPadding(f: () -> Float, from: Dp, to: Dp, bottom: Dp = 0.dp) = layout { m, c ->
    val t = f()
    val h = lerp(from, to, t).roundToPx()
    val b = (bottom * t).roundToPx()
    val p = m.measure(c.offset(-2 * h, -b))
    layout(p.width + 2 * h, p.height + b) { p.placeRelative(h, 0) }
}

@Composable
private fun TabStrip(tab: Tab, onTab: (Tab) -> Unit, running: Boolean, recording: Boolean) {
    val density = LocalDensity.current
    var width by remember { mutableIntStateOf(0) }
    val n = Tab.entries.size
    // Same spots as Arrangement.SpaceEvenly gives the items. Read at layout and draw time, so the
    // pill stays on its tab while the bar's width changes, as it does when the bar lifts off.
    fun slot(): Float = with(density) { (width - n * ItemWidth.toPx()) / (n + 1) + ItemWidth.toPx() }
    fun centerAt(pos: Float): Float = with(density) { slot() * pos + slot() - ItemWidth.toPx() / 2 }

    // The pill's place in tabs (0, 1, 2), not pixels.
    val pos = remember { Animatable(tab.ordinal.toFloat()) }
    val pulse = remember { Animatable(1f) }
    val ring = remember { Animatable(1f) }
    val placed = width > 0
    LaunchedEffect(tab) {
        val target = tab.ordinal.toFloat()
        if (pos.value == target && !pos.isRunning) return@LaunchedEffect // first show
        launch { pos.animateTo(target, spring(dampingRatio = 0.62f, stiffness = 340f)) }
        launch {
            // squeezed on take-off, overshoots on arrival
            pulse.animateTo(0.86f, tween(90))
            pulse.animateTo(1f, spring(dampingRatio = 0.32f, stiffness = 420f))
        }
        launch {
            delay(140) // about when the pill reaches the new tab
            ring.snapTo(0f)
            ring.animateTo(1f, tween(560, easing = LinearOutSlowInEasing))
        }
    }

    val dark = LocalHw.current.isDark
    val pill = if (dark) Color.White.copy(alpha = 0.14f) else Color(0xFF0A0D12).copy(alpha = 0.08f)
    val pillShine = Color.White.copy(alpha = if (dark) 0.22f else 0.9f)
    val ringColor = Hw.Text
    Box(Modifier.fillMaxWidth().onSizeChanged { width = it.width }) {
        if (placed) {
            Box(
                Modifier
                    .size(ItemWidth, ItemHeight)
                    .layout { m, c ->
                        val p = m.measure(c)
                        layout(p.width, p.height) {
                            p.placeRelative((centerAt(pos.value) - p.width / 2f).roundToInt(), 0)
                        }
                    }
                    .drawBehind {
                        // the stretch follows the pill's speed, like something with mass
                        val stretch = (abs(pos.velocity) * slot() * 0.012f).coerceAtMost(26.dp.toPx())
                        val s = pulse.value
                        val w = (size.width + stretch) * s
                        val h = size.height * (1f + (1f - s) * 0.4f).coerceIn(0.94f, 1.05f) - stretch * 0.12f
                        val tl = Offset((size.width - w) / 2, (size.height - h) / 2)
                        drawRoundRect(pill, tl, Size(w, h), CornerRadius(h / 2))
                        // a lit upper edge, so the pill reads as a drop of glass
                        drawRoundRect(
                            Brush.verticalGradient(listOf(pillShine, Color.Transparent), tl.y, tl.y + h * 0.6f),
                            tl + Offset(0.5f, 0.5f), Size(w - 1f, h - 1f), CornerRadius(h / 2),
                            style = Stroke(1.dp.toPx()),
                        )
                        val r = ring.value
                        if (r < 1f) {
                            val g = 1f + 0.35f * r
                            val rw = size.width * g; val rh = size.height * (1f + 0.5f * r)
                            drawRoundRect(
                                ringColor.copy(alpha = 0.35f * (1f - r)),
                                Offset((size.width - rw) / 2, (size.height - rh) / 2), Size(rw, rh),
                                CornerRadius(rh / 2), style = Stroke(2.dp.toPx() * (1f - r) + 0.5f),
                            )
                        }
                    },
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (t in Tab.entries) {
                val dot = when (t) {
                    Tab.HOME -> if (running) Hw.LedOn else null
                    Tab.TRAFFIC -> if (recording) Hw.Danger else null
                    else -> null
                }
                NavItem(t, t == tab, dot, { onTab(t) }, pill.takeIf { !placed })
            }
        }
    }
}

@Composable
private fun NavItem(t: Tab, on: Boolean, dot: Color?, onClick: () -> Unit, fallbackPill: Color?) {
    val tint by animateColorAsState(if (on) Hw.Text else Hw.TextDim, tween(220), label = "tint")
    val scale = remember { Animatable(1f) }
    var seen by remember { mutableStateOf(on) }
    LaunchedEffect(on) {
        if (!on) { scale.animateTo(1f, tween(150)); return@LaunchedEffect }
        if (seen) return@LaunchedEffect.also { seen = false } // already selected at first show
        scale.snapTo(0.72f)
        scale.animateTo(1f, spring(dampingRatio = 0.3f, stiffness = 520f))
    }
    Box(
        Modifier
            .size(ItemWidth, ItemHeight)
            .clip(RoundedCornerShape(22.dp))
            .then(if (on && fallbackPill != null) Modifier.background(fallbackPill) else Modifier)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .semantics {
                contentDescription = t.label
                selected = on
                role = Role.Tab
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.graphicsLayer {
            scaleX = scale.value; scaleY = scale.value
            // a little hop with the pulse
            translationY = (scale.value - 1f) * 18.dp.toPx()
        }) { NavIcon(t, tint) }
        if (dot != null) {
            Box(Modifier.align(Alignment.Center).offset(x = 13.dp, y = (-10).dp).size(7.dp).background(dot, CircleShape))
        }
    }
}

@Composable
private fun NavIcon(t: Tab, tint: Color) {
    val s = 22.dp
    when (t) {
        Tab.HOME -> Image(painterResource(R.drawable.ic_stat), null, Modifier.size(s), colorFilter = ColorFilter.tint(tint))
        Tab.TRAFFIC -> Canvas(Modifier.size(s)) {
            // an upload and a download arrow, side by side
            val w = size.width; val h = size.height
            val st = Stroke(w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            val up = Path().apply {
                moveTo(w * 0.32f, h * 0.84f); lineTo(w * 0.32f, h * 0.16f)
                moveTo(w * 0.14f, h * 0.34f); lineTo(w * 0.32f, h * 0.16f); lineTo(w * 0.50f, h * 0.34f)
            }
            val down = Path().apply {
                moveTo(w * 0.68f, h * 0.16f); lineTo(w * 0.68f, h * 0.84f)
                moveTo(w * 0.50f, h * 0.66f); lineTo(w * 0.68f, h * 0.84f); lineTo(w * 0.86f, h * 0.66f)
            }
            drawPath(up, tint, style = st)
            drawPath(down, tint, style = st)
        }
        Tab.PROFILES -> Canvas(Modifier.size(s)) {
            // signal bars: network conditions
            val w = size.width; val h = size.height
            val bw = w * 0.13f
            for (i in 0 until 4) {
                val x = w * (0.16f + i * 0.22f)
                val top = h * (0.70f - i * 0.18f)
                drawLine(tint, Offset(x + bw / 2, h * 0.84f), Offset(x + bw / 2, top), strokeWidth = bw, cap = StrokeCap.Round)
            }
        }
    }
}
