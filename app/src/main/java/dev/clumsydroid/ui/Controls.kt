package dev.clumsydroid.ui

import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.delay
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalWindowInfo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible

/**
 * Hardware-panel palettes. Every text/background pair meets WCAG AA (4.5:1 for text, 3:1 for
 * key rims, LEDs and focus rims) in both; Accent is the readable green for text and rims,
 * LedOn the lamp itself.
 */
@Immutable
data class HwPalette(
    val background: Color, val panel: Color, val panelEdge: Color, val divider: Color,
    val key: Color, val keyTop: Color, val keyEdge: Color, val field: Color,
    val text: Color, val textDim: Color,
    /** Face, label and LED of a key that is on: a lit key, not just a green outline. */
    val keyOn: Color, val keyOnText: Color, val keyOnLed: Color, val glow: Float,
    val ledOn: Color, val ledFlash: Color, val accent: Color, val danger: Color,
    val disabledAlpha: Float, val isDark: Boolean,
)

val DarkHw = HwPalette(
    background = Color(0xFF08090C), panel = Color(0xFF1A1E25), panelEdge = Color(0xFF2E3440),
    divider = Color(0xFF3A404D), key = Color(0xFF252A33), keyTop = Color(0xFF313844),
    keyEdge = Color(0xFF6E7889), field = Color(0xFF08090C),
    text = Color(0xFFF4F6FA), textDim = Color(0xFFAAB2C0),
    keyOn = Color(0xFF225747), keyOnText = Color(0xFFFFFFFF), keyOnLed = Color(0xFF1EF08F), glow = 0.35f,
    ledOn = Color(0xFF1EF08F), ledFlash = Color(0xFFD2FFE9), accent = Color(0xFF1EF08F),
    danger = Color(0xFFFF6B61), disabledAlpha = 0.42f, isDark = true,
)

val LightHw = HwPalette(
    background = Color(0xFFD8DDE5), panel = Color(0xFFFFFFFF), panelEdge = Color(0xFFBCC3CE),
    divider = Color(0xFFBCC3CE), key = Color(0xFFF1F3F7), keyTop = Color(0xFFFFFFFF),
    keyEdge = Color(0xFF5C6474), field = Color(0xFFE8EBF0),
    text = Color(0xFF0A0D12), textDim = Color(0xFF464D5B),
    keyOn = Color(0xFF00703F), keyOnText = Color(0xFFFFFFFF), keyOnLed = Color(0xFFB9FFDC), glow = 0.22f,
    ledOn = Color(0xFF00703F), ledFlash = Color(0xFF34D399), accent = Color(0xFF00703F),
    danger = Color(0xFFC8231A), disabledAlpha = 0.5f, isDark = false,
)

val LocalHw = staticCompositionLocalOf { DarkHw }

/**
 * Asks the host window for key focus while a value is edited, and gives it back after. The
 * floating panel is not focusable (like the volume panel, the app underneath keeps focus);
 * an activity window needs nothing.
 */
val LocalKeyFocus = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

/** Current palette, read from [LocalHw]. */
object Hw {
    val Background: Color @Composable @ReadOnlyComposable get() = LocalHw.current.background
    val Panel: Color @Composable @ReadOnlyComposable get() = LocalHw.current.panel
    val PanelEdge: Color @Composable @ReadOnlyComposable get() = LocalHw.current.panelEdge
    val Divider: Color @Composable @ReadOnlyComposable get() = LocalHw.current.divider
    val Key: Color @Composable @ReadOnlyComposable get() = LocalHw.current.key
    val KeyTop: Color @Composable @ReadOnlyComposable get() = LocalHw.current.keyTop
    val KeyEdge: Color @Composable @ReadOnlyComposable get() = LocalHw.current.keyEdge
    val Field: Color @Composable @ReadOnlyComposable get() = LocalHw.current.field
    val Text: Color @Composable @ReadOnlyComposable get() = LocalHw.current.text
    val TextDim: Color @Composable @ReadOnlyComposable get() = LocalHw.current.textDim
    val LedOn: Color @Composable @ReadOnlyComposable get() = LocalHw.current.ledOn
    val Accent: Color @Composable @ReadOnlyComposable get() = LocalHw.current.accent
    val Danger: Color @Composable @ReadOnlyComposable get() = LocalHw.current.danger

    val Mono = FontFamily.Monospace
    val Label: TextStyle @Composable @ReadOnlyComposable
        get() = TextStyle(color = TextDim, fontSize = 10.sp, letterSpacing = 0.6.sp)
    val Value: TextStyle @Composable @ReadOnlyComposable
        get() = TextStyle(color = Text, fontSize = 12.sp)
    /** Number fields: monospace, so digits line up. */
    val Number: TextStyle @Composable @ReadOnlyComposable
        get() = TextStyle(color = Text, fontSize = 12.sp, fontFamily = Mono)
    /** Live counters in running text: same-width digits so they do not jiggle, without monospace letters. */
    val Counter: TextStyle @Composable @ReadOnlyComposable
        get() = Label.copy(fontFeatureSettings = "tnum")
}

/** A panel section, like a channel strip. */
@Composable
fun HwPanel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .background(Hw.Panel, RoundedCornerShape(12.dp))
            .border(1.dp, Hw.PanelEdge, RoundedCornerShape(12.dp))
            .padding(10.dp)
    ) { content() }
}

/**
 * A raised hardware key with a status LED: grey when off, green (and a green rim) when on.
 */
@Composable
fun HwKey(
    label: String,
    on: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 30.dp,
    led: Boolean = true,
    bold: Boolean = false,
    armed: Boolean = false,
    flash: Boolean = false,
    fontSize: androidx.compose.ui.unit.TextUnit = 11.sp,
    hPad: Dp = 10.dp,
    alignStart: Boolean = false,
    /** Drawn before the label, in the label's colour unless [iconColor] is given. */
    icon: HwIcon? = null,
    iconColor: Color? = null,
    iconSize: Dp = 16.dp,
) {
    val p = LocalHw.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier
            .height(height)
            // A lit key glows past its edge; the filled face also tells "on" apart without colour alone.
            .then(if (on) Modifier.drawBehind {
                drawRoundRect(p.accent.copy(alpha = p.glow), topLeft = Offset(-2.dp.toPx(), -2.dp.toPx()),
                    size = Size(size.width + 4.dp.toPx(), size.height + 4.dp.toPx()),
                    cornerRadius = CornerRadius(10.dp.toPx()))
            } else Modifier)
            .background(
                when {
                    on -> SolidColor(p.keyOn)
                    pressed -> SolidColor(p.key)
                    else -> Brush.verticalGradient(listOf(p.keyTop, p.key))
                },
                shape,
            )
            // Armed: chosen but not live (a direction of a function that is off), outlined in green.
            .border(if (armed && !on) 1.5.dp else 1.dp, if (on || armed) p.accent else p.keyEdge, shape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = hPad),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (alignStart) Arrangement.Start else Arrangement.Center,
    ) {
        // Left-aligned keys carry the LED at the far end, so labels stay in one column.
        if (led && on && !alignStart) {
            Led(true, flash = flash, color = p.keyOnLed)
            Spacer(Modifier.width(6.dp))
        }
        val ink = if (on) p.keyOnText else if (armed) p.accent else p.textDim
        if (icon != null) {
            HwGlyph(icon, iconColor ?: ink, iconSize)
            Spacer(Modifier.width(5.dp))
        }
        // Shrinks rather than cuts the label when the key is narrow (small screen, large font).
        androidx.compose.foundation.text.BasicText(
            label,
            style = androidx.compose.ui.text.TextStyle(
                color = ink,
                fontSize = fontSize,
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium,
                letterSpacing = 0.5.sp,
            ),
            maxLines = 1,
            softWrap = false,
            autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 7.sp, maxFontSize = fontSize, stepSize = 0.5.sp),
            modifier = if (alignStart) Modifier.weight(1f) else Modifier,
        )
        if (led && on && alignStart) {
            Spacer(Modifier.width(6.dp))
            Led(true, flash = flash, color = p.keyOnLed)
        }
    }
}

enum class HwIcon {
    PAUSE, PLAY, STOP, CLOSE, LIST, HELP, REC, TRASH, SHARE, VIEW,
    // Lucide outlines (24 units): one per function, plus the row controls.
    TIMER, BAN, GAUGE, COPY, SHUFFLE, ZAP, ROTATE, ACTIVITY, INFO, CHEVRON_DOWN, CHEVRON_UP, CHECK,
    ARROW_DOWN, ARROW_UP, ARROW_UP_DOWN, EXPAND, EXTERNAL_LINK, CIRCLE_HELP,
    // The About & help page.
    BOOK, FUNNEL, TERMINAL, DOWNLOAD, GITHUB, BUG, SHIELD, SCALE, CHEVRON_RIGHT,
}

private fun svgPaths(vararg d: String) = d.map { androidx.compose.ui.graphics.vector.PathParser().parsePathString(it).toPath() }

private val TRASH_PATHS by lazy {
    svgPaths("M10 11v6", "M14 11v6", "M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6", "M3 6h18",
        "M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2")
}
private val SHARE_PATHS by lazy {
    svgPaths("M21 5a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "M9 12a3 3 0 1 1-6 0a3 3 0 1 1 6 0",
        "M21 19a3 3 0 1 1-6 0a3 3 0 1 1 6 0", "M8.59 13.51L15.42 17.49", "M15.41 6.51L8.59 10.49")
}

private val VIEW_PATHS by lazy {
    svgPaths("M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0",
        "M15 12a3 3 0 1 1-6 0a3 3 0 1 1 6 0")
}

private val LUCIDE by lazy {
    mapOf(
        HwIcon.TIMER to svgPaths("M10 2h4", "M12 14l3-3", "M20 14a8 8 0 1 1-16 0a8 8 0 1 1 16 0"),
        HwIcon.BAN to svgPaths("M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0", "M4.93 4.93l14.14 14.14"),
        HwIcon.GAUGE to svgPaths("M12 14l4-4", "M3.34 19a10 10 0 1 1 17.32 0"),
        HwIcon.COPY to svgPaths("M10 8h10a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H10a2 2 0 0 1-2-2V10a2 2 0 0 1 2-2z",
            "M4 16a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2"),
        HwIcon.SHUFFLE to svgPaths("M2 18h1.4c1.3 0 2.5-.6 3.3-1.7l6.1-8.6c.7-1.1 2-1.7 3.3-1.7H22", "M18 2l4 4-4 4",
            "M2 6h1.9c1.5 0 2.9.9 3.6 2.2", "M22 18h-5.9c-1.3 0-2.6-.7-3.3-1.8l-.5-.8", "M18 14l4 4-4 4"),
        HwIcon.ZAP to svgPaths("M13 2L3 14h9l-1 8 10-12h-9l1-8z"),
        HwIcon.ROTATE to svgPaths("M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8", "M3 3v5h5"),
        HwIcon.ACTIVITY to svgPaths("M22 12h-4l-3 9L9 3l-3 9H2"),
        HwIcon.INFO to svgPaths("M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0", "M12 16v-4", "M12 8h.01"),
        HwIcon.CHEVRON_DOWN to svgPaths("M6 9l6 6 6-6"),
        HwIcon.CHEVRON_UP to svgPaths("M18 15l-6-6-6 6"),
        HwIcon.CHECK to svgPaths("M20 6L9 17l-5-5"),
        HwIcon.ARROW_DOWN to svgPaths("M12 4v16", "M19 13l-7 7-7-7"),
        HwIcon.ARROW_UP to svgPaths("M12 20V4", "M5 11l7-7 7 7"),
        HwIcon.EXTERNAL_LINK to svgPaths("M15 3h6v6", "M10 14 21 3",
            "M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"),
        HwIcon.CIRCLE_HELP to svgPaths("M22 12a10 10 0 1 1-20 0a10 10 0 1 1 20 0",
            "M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3", "M12 17h.01"),
        HwIcon.EXPAND to svgPaths("M15 3h6v6", "M9 21H3v-6", "M21 3l-7 7", "M3 21l7-7"),
        HwIcon.ARROW_UP_DOWN to svgPaths("M21 16l-4 4-4-4", "M17 20V4", "M3 8l4-4 4 4", "M7 4v16"),
        HwIcon.BOOK to svgPaths("M12 7v14",
            "M3 18a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h5a4 4 0 0 1 4 4 4 4 0 0 1 4-4h5a1 1 0 0 1 1 1v13a1 1 0 0 1-1 1h-6a3 3 0 0 0-3 3 3 3 0 0 0-3-3z"),
        HwIcon.FUNNEL to svgPaths("M10 20a1 1 0 0 0 .553.895l2 1A1 1 0 0 0 14 21v-7a2 2 0 0 1 .517-1.341L21.74 4.67A1 1 0 0 0 21 3H3a1 1 0 0 0-.742 1.67l7.225 7.989A2 2 0 0 1 10 14z"),
        HwIcon.TERMINAL to svgPaths("M4 17l6-6-6-6", "M12 19h8"),
        HwIcon.DOWNLOAD to svgPaths("M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4", "M7 10l5 5 5-5", "M12 15V3"),
        HwIcon.GITHUB to svgPaths(
            "M15 22v-4a4.8 4.8 0 0 0-1-3.5c3 0 6-2 6-5.5.08-1.25-.27-2.48-1-3.5.28-1.15.28-2.35 0-3.5 0 0-1 0-3 1.5-2.64-.5-5.36-.5-8 0C6 2 5 2 5 2c-.3 1.15-.3 2.35 0 3.5A5.403 5.403 0 0 0 4 9c0 3.5 3 5.5 6 5.5-.39.49-.68 1.05-.85 1.65-.17.6-.22 1.23-.15 1.85v4",
            "M9 18c-4.51 2-5-2-7-2"),
        HwIcon.BUG to svgPaths("M8 2l1.88 1.88", "M14.12 3.88L16 2", "M9 7.13v-1a3.003 3.003 0 1 1 6 0v1",
            "M12 20c-3.3 0-6-2.7-6-6v-3a4 4 0 0 1 4-4h4a4 4 0 0 1 4 4v3c0 3.3-2.7 6-6 6", "M12 20v-9",
            "M6.53 9C4.6 8.8 3 7.1 3 5", "M6 13H2", "M3 21c0-2.1 1.7-3.9 3.8-4", "M20.97 5c0 2.1-1.6 3.8-3.5 4",
            "M22 13h-4", "M17.2 17c2.1.1 3.8 1.9 3.8 4"),
        HwIcon.SHIELD to svgPaths("M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"),
        HwIcon.SCALE to svgPaths("M16 16l3-8 3 8c-.87.65-1.92 1-3 1s-2.13-.35-3-1z",
            "M2 16l3-8 3 8c-.87.65-1.92 1-3 1s-2.13-.35-3-1z", "M7 21h10", "M12 3v18", "M3 7h2c2 0 5-1 7-2 2 1 5 2 7 2h2"),
        HwIcon.CHEVRON_RIGHT to svgPaths("M9 18l6-6-6-6"),
    )
}

/** Small glyphs drawn on canvas, so no icon library is needed. */
@Composable
fun HwGlyph(icon: HwIcon, color: Color, size: Dp = 12.dp) {
    Box(Modifier.size(size).drawBehind {
        val w = this.size.width
        val h = this.size.height
        val stroke = w * 0.16f
        when (icon) {
            HwIcon.PAUSE -> {
                drawRect(color, Offset(w * 0.15f, 0f), Size(w * 0.24f, h))
                drawRect(color, Offset(w * 0.61f, 0f), Size(w * 0.24f, h))
            }
            HwIcon.PLAY -> drawPath(androidx.compose.ui.graphics.Path().apply {
                moveTo(w * 0.15f, 0f); lineTo(w, h / 2); lineTo(w * 0.15f, h); close()
            }, color)
            HwIcon.STOP -> drawRoundRect(color, Offset(w * 0.08f, h * 0.08f), Size(w * 0.84f, h * 0.84f),
                CornerRadius(w * 0.12f))
            HwIcon.REC -> drawCircle(color, w * 0.42f, Offset(w / 2, h / 2))
            HwIcon.HELP -> {
                val r = w * 0.27f
                drawArc(color, 180f, 270f, false, Offset(w * 0.5f - r, h * 0.04f), Size(r * 2, r * 2),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(stroke,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round))
                drawLine(color, Offset(w * 0.5f, h * 0.04f + r * 2), Offset(w * 0.5f, h * 0.66f), stroke,
                    androidx.compose.ui.graphics.StrokeCap.Round)
                drawCircle(color, stroke * 0.7f, Offset(w * 0.5f, h * 0.92f))
            }
            HwIcon.LIST -> for (k in 0..2) {
                val y = h * (0.18f + 0.32f * k)
                drawLine(color, Offset(w * 0.08f, y), Offset(w * 0.92f, y), stroke,
                    androidx.compose.ui.graphics.StrokeCap.Round)
            }
            // Lucide "trash", "share-2" and "eye" (24-unit outlines), scaled to the glyph.
            HwIcon.TRASH, HwIcon.SHARE, HwIcon.VIEW -> {
                val k = w / 24f
                scale(k, k, pivot = Offset.Zero) {
                    val st = androidx.compose.ui.graphics.drawscope.Stroke(2.4f,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                    val paths = when (icon) { HwIcon.TRASH -> TRASH_PATHS; HwIcon.SHARE -> SHARE_PATHS; else -> VIEW_PATHS }
                    for (path in paths) drawPath(path, color, style = st)
                }
            }
            HwIcon.TIMER, HwIcon.BAN, HwIcon.GAUGE, HwIcon.COPY, HwIcon.SHUFFLE, HwIcon.ZAP, HwIcon.ROTATE,
            HwIcon.ACTIVITY, HwIcon.INFO, HwIcon.EXTERNAL_LINK, HwIcon.CIRCLE_HELP, HwIcon.CHEVRON_DOWN, HwIcon.CHEVRON_UP, HwIcon.CHECK,
            HwIcon.ARROW_DOWN, HwIcon.ARROW_UP, HwIcon.ARROW_UP_DOWN, HwIcon.EXPAND,
            HwIcon.BOOK, HwIcon.FUNNEL, HwIcon.TERMINAL, HwIcon.DOWNLOAD, HwIcon.GITHUB, HwIcon.BUG,
            HwIcon.SHIELD, HwIcon.SCALE, HwIcon.CHEVRON_RIGHT -> {
                val k = w / 24f
                scale(k, k, pivot = Offset.Zero) {
                    val heavy = icon == HwIcon.CHECK || icon == HwIcon.ARROW_DOWN || icon == HwIcon.ARROW_UP || icon == HwIcon.ARROW_UP_DOWN
                    val st = androidx.compose.ui.graphics.drawscope.Stroke(if (heavy) 3f else 2f,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
                    for (path in LUCIDE.getValue(icon)) drawPath(path, color, style = st)
                }
            }
            HwIcon.CLOSE -> {
                drawLine(color, Offset(w * 0.1f, h * 0.1f), Offset(w * 0.9f, h * 0.9f), stroke,
                    androidx.compose.ui.graphics.StrokeCap.Round)
                drawLine(color, Offset(w * 0.9f, h * 0.1f), Offset(w * 0.1f, h * 0.9f), stroke,
                    androidx.compose.ui.graphics.StrokeCap.Round)
            }
        }
    })
}

/**
 * Icon-only key that asks before acting, like the clear button of iOS lock-screen
 * notifications: the first tap reveals the label next to the icon, the second tap runs [onConfirm].
 * Left alone for 3 s, or when another key gets armed, it folds back to the icon.
 */
@Composable
fun ConfirmKey(
    icon: HwIcon,
    label: String,
    armed: Boolean,
    onArm: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    danger: Boolean = false,
    height: Dp = 32.dp,
) {
    val p = LocalHw.current
    val shape = RoundedCornerShape(8.dp)
    val tint = if (danger) p.danger else p.accent
    LaunchedEffect(armed) {
        if (armed) { delay(3000); onArm(false) }
    }
    Row(
        Modifier
            .height(height)
            .widthIn(min = height)
            .animateContentSize()
            .background(
                if (armed) SolidColor(tint.copy(alpha = 0.14f)) else Brush.verticalGradient(listOf(p.keyTop, p.key)),
                shape,
            )
            .border(if (armed) 1.5.dp else 1.dp, if (armed) tint else p.keyEdge, shape)
            .clickable(onClickLabel = label) { if (armed) { onArm(false); onConfirm() } else onArm(true) }
            .semantics { contentDescription = label }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        HwGlyph(icon, if (armed) tint else p.text, size = if (icon.outline) 16.dp else 12.dp)
        if (armed) {
            Spacer(Modifier.width(7.dp))
            Text(label, color = tint, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                letterSpacing = 0.5.sp, maxLines = 1, softWrap = false)
        }
    }
}

/** Outline icons (Lucide) read better a little larger than the filled glyphs. */
val HwIcon.outline: Boolean get() = this == HwIcon.TRASH || this == HwIcon.SHARE || this == HwIcon.VIEW

/** A key with an icon and a label, e.g. SHARE. */
@Composable
fun IconTextKey(icon: HwIcon, label: String, onClick: () -> Unit, height: Dp = 30.dp) {
    val p = LocalHw.current
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .height(height)
            .background(Brush.verticalGradient(listOf(p.keyTop, p.key)), shape)
            .border(1.dp, p.keyEdge, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        HwGlyph(icon, p.text, size = if (icon.outline) 16.dp else 12.dp)
        Text(label, color = p.text, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp,
            maxLines = 1, softWrap = false)
    }
}

/** A square key showing only an icon; [on] lights it like any other key. */
@Composable
fun IconKey(icon: HwIcon, label: String, on: Boolean, onClick: () -> Unit, size: Dp = 28.dp) {
    val p = LocalHw.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .size(size)
            .background(if (on) SolidColor(p.keyOn) else Brush.verticalGradient(listOf(p.keyTop, p.key)), shape)
            .border(1.dp, if (on) p.accent else p.keyEdge, shape)
            .clickable(onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { HwGlyph(icon, if (on) p.keyOnText else p.text) }
}

/** Status LED, only drawn while it means something. [flash]: activity blink. */
@Composable
fun Led(on: Boolean, size: Dp = 7.dp, flash: Boolean = false, color: Color? = null) {
    if (!on) return
    val p = LocalHw.current
    Box(
        Modifier
            .size(size)
            .drawBehind {
                drawCircle(
                    (color ?: p.ledOn).copy(alpha = if (flash) 0.6f else 0.3f),
                    radius = this.size.minDimension * if (flash) 1.6f else 1.1f,
                )
            }
            .background(if (flash) p.ledFlash else color ?: p.ledOn, CircleShape)
    )
}

/**
 * Figma-style value: a quiet box showing `value unit` as text. Tap it to edit: the unit hides and
 * a ✓ key appears on the right. ✓, Done, Back, closing the keyboard or leaving the field all
 * commit; a value [accept] refuses (an empty one included) snaps back to the old one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ValueField(
    label: String?,
    value: String,
    unit: String,
    accept: (String) -> Boolean,
    modifier: Modifier = Modifier,
    decimal: Boolean = false,
    enabled: Boolean = true,
    text: Boolean = false,
    placeholder: String = "",
    /** Opens already editing, e.g. right after a key asked for the value. */
    autoEdit: Boolean = false,
    height: Dp = 28.dp,
    /** At the end while not editing, e.g. a CHANGE key; its own taps don't start an edit. */
    trailing: (@Composable () -> Unit)? = null,
    /** Inner side padding and text size, to match a neighbouring row (FILTER under TARGET). */
    hPad: Dp = 7.dp,
    fontSize: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
) {
    val isText = text
    val style = (if (isText) Hw.Value else Hw.Number).let {
        if (fontSize == androidx.compose.ui.unit.TextUnit.Unspecified) it else it.copy(fontSize = fontSize)
    }
    var editing by remember { mutableStateOf(autoEdit) }
    @Suppress("NAME_SHADOWING")
    var text by remember { mutableStateOf(TextFieldValue(value)) }
    var invalid by remember { mutableStateOf(false) }
    // onFocusChanged also fires "unfocused" when the field first appears; only a real loss commits.
    var hadFocus by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val shape = RoundedCornerShape(6.dp)
    val keyFocus = LocalKeyFocus.current
    val window = LocalWindowInfo.current

    fun commit() {
        if (!editing) return
        val ok = accept(if (isText) text.text.trim() else text.text.trim().replace(',', '.'))
        invalid = !ok && text.text.isNotBlank()
        editing = false
        keyFocus(false)
    }

    Column(modifier.alpha(if (enabled) 1f else LocalHw.current.disabledAlpha)) {
        if (label != null) {
            Text(label.uppercase(), style = Hw.Label)
            Spacer(Modifier.height(3.dp))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(height)
                .background(Hw.Field, shape)
                .border(
                    1.dp,
                    when {
                        editing -> Hw.Accent
                        invalid -> Hw.Danger
                        else -> Color.Transparent
                    },
                    shape,
                )
                .clickable(enabled = !editing) {
                    text = TextFieldValue(value, TextRange(0, value.length))
                    invalid = false
                    hadFocus = false
                    editing = true
                }
                .padding(start = hPad, end = if (editing) 3.dp else hPad),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (editing) {
                LaunchedEffect(Unit) {
                    keyFocus(true)
                    // The keyboard only opens once the window has focus.
                    withTimeoutOrNull(600) { snapshotFlow { window.isWindowFocused }.first { it } }
                    focus.requestFocus()
                }
                DisposableEffect(Unit) { onDispose { keyFocus(false) } }
                // Back with the keyboard up only hides it: that, too, ends the edit.
                val ime = WindowInsets.isImeVisible
                var imeShown by remember { mutableStateOf(false) }
                LaunchedEffect(ime) {
                    if (ime) imeShown = true else if (imeShown) commit()
                }
                // A hidden tab stays composed: leaving it ends the edit, so its back handler and
                // key focus do not linger behind another tab.
                val tabActive = LocalTabActive.current
                LaunchedEffect(tabActive) { if (!tabActive) commit() }
                // The floating panel has no back dispatcher; it ends edits by losing focus instead.
                if (LocalOnBackPressedDispatcherOwner.current != null) BackHandler { commit() }
                if (text.text.isEmpty() && placeholder.isNotEmpty()) {
                    Text(placeholder, style = style.copy(color = Hw.TextDim), maxLines = 1)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        textStyle = style,
                        cursorBrush = SolidColor(Hw.Accent),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = when {
                                isText -> KeyboardType.Ascii
                                decimal -> KeyboardType.Decimal
                                else -> KeyboardType.Number
                            },
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { commit() }),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focus)
                            .onFocusChanged {
                                if (it.isFocused) hadFocus = true else if (hadFocus) commit()
                            },
                    )
                    Spacer(Modifier.width(4.dp))
                    val k = (height - 6.dp).coerceIn(20.dp, 30.dp)
                    Box(
                        Modifier
                            .size(k)
                            .background(LocalHw.current.keyOn, CircleShape)
                            .semantics { contentDescription = "Done" }
                            .clickable { commit() },
                        contentAlignment = Alignment.Center,
                    ) { HwGlyph(HwIcon.CHECK, LocalHw.current.keyOnText, k * 0.55f) }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (value.isEmpty()) Text(placeholder, style = Hw.Value.copy(color = Hw.TextDim,
                        fontSize = if (isText) style.fontSize else Hw.Value.fontSize),
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    // With a trailing key the text takes all the room, so the key stays at the end.
                    else Text(value, style = style, modifier = Modifier.weight(1f, fill = trailing != null),
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Spacer(Modifier.width(3.dp))
                    Text(unit, style = style.copy(color = Hw.TextDim), maxLines = 1, softWrap = false)
                    if (trailing != null) {
                        if (value.isEmpty()) Spacer(Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        trailing()
                    }
                }
            }
        }
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), style = Hw.Label.copy(fontSize = 11.sp, letterSpacing = 1.4.sp), modifier = modifier.padding(start = 2.dp))
}
