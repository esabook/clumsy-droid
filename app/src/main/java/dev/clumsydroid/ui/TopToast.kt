package dev.clumsydroid.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class ToastType { INFO, SUCCESS, WARNING, ERROR }

/**
 * A coloured toast at the top of the screen, after CisaMobile's AppToast: a card with an icon
 * over a gradient of its colour fading down from the top edge. Tap it or swipe it up to close;
 * it closes by itself after a time that grows with the text. Shown by [TopToastHost], which the
 * activity and the floating panel each place over their content.
 */
object TopToast {
    class Message(val text: String, val type: ToastType, val id: Long = System.nanoTime())

    private val _current = MutableStateFlow<Message?>(null)
    val current: StateFlow<Message?> = _current

    fun show(text: String, type: ToastType = ToastType.INFO) {
        _current.value = Message(text, type)
    }

    fun dismiss(m: Message) {
        if (_current.value?.id == m.id) _current.value = null
    }

    fun durationMs(m: Message): Long =
        (1800L + m.text.length * 45L).coerceIn(2500L, 6000L) + if (m.type == ToastType.ERROR) 1000L else 0L
}

private fun ToastType.color(): Color = when (this) {
    ToastType.INFO -> Color(0xFF3B82F6)
    ToastType.SUCCESS -> Color(0xFF22A55B)
    ToastType.WARNING -> Color(0xFFE5A50A)
    ToastType.ERROR -> Color(0xFFE5484D)
}

private fun ToastType.glyph(): String = when (this) {
    ToastType.INFO -> "i"
    ToastType.SUCCESS -> "✓"
    ToastType.WARNING -> "!"
    ToastType.ERROR -> "×"
}

/** Place last in a full-size Box so it draws over the content. */
@Composable
fun BoxScope.TopToastHost(insetTop: Boolean = true) {
    val msg by TopToast.current.collectAsState()
    val m = msg ?: return
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val offset = remember(m.id) { Animatable(-32f) }   // dp
    val alpha = remember(m.id) { Animatable(0f) }
    val iconScale = remember(m.id) { Animatable(0.4f) }

    suspend fun close() {
        launchBoth(
            { alpha.animateTo(0f, tween(180, easing = FastOutLinearInEasing)) },
            { offset.animateTo(-40f, tween(180, easing = FastOutLinearInEasing)) },
        )
        TopToast.dismiss(m)
    }

    LaunchedEffect(m.id) {
        when (m.type) {
            ToastType.ERROR -> haptic.performHapticFeedback(HapticFeedbackType.Reject)
            ToastType.WARNING -> haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            else -> Unit
        }
        launch { alpha.animateTo(1f, tween(300, easing = LinearOutSlowInEasing)) }
        launch { offset.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)) }
        launch { delay(120); iconScale.animateTo(1f, spring(dampingRatio = 0.35f, stiffness = Spring.StiffnessMedium)) }
        delay(TopToast.durationMs(m))
        close()
    }

    val c = m.type.color()
    val panel = Hw.Panel
    val cardBg = lerp(panel, c, 0.16f)
    val strong = lerp(panel, c, 0.38f)
    Box(
        Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .graphicsLayer { this.alpha = alpha.value }
            .background(Brush.verticalGradient(
                0f to strong.copy(alpha = 1f), 0.45f to strong.copy(alpha = 0.92f),
                0.75f to lerp(panel, c, 0.22f).copy(alpha = 0.6f), 1f to Color.Transparent,
            ))
            .then(if (insetTop) Modifier.statusBarsPadding() else Modifier)
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 56.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .graphicsLayer { translationY = with(density) { offset.value.dp.toPx() } }
                .shadow(6.dp, RoundedCornerShape(14.dp))
                .background(cardBg, RoundedCornerShape(14.dp))
                .border(1.dp, lerp(panel, c, 0.45f), RoundedCornerShape(14.dp))
                .pointerInput(m.id) {
                    var dragged = 0f
                    detectVerticalDragGestures(
                        onDragStart = { dragged = 0f },
                        onVerticalDrag = { _, dy ->
                            dragged = (dragged + dy).coerceAtMost(0f)
                            scope.launch { offset.snapTo(with(density) { dragged.toDp().value }) }
                        },
                        onDragEnd = {
                            scope.launch {
                                if (dragged < -24f) close() else offset.animateTo(0f, tween(150))
                            }
                        },
                    )
                }
                .pointerInput(m.id) {
                    detectTapGestures { scope.launch { close() } }
                }
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = m.text
                }
                .padding(start = 14.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(22.dp)
                    .graphicsLayer { scaleX = iconScale.value; scaleY = iconScale.value }
                    .background(c, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(m.type.glyph(), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            Text(m.text, color = Hw.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 19.sp,
                maxLines = 5, modifier = Modifier.weight(1f))
        }
    }
}

private suspend fun launchBoth(a: suspend () -> Unit, b: suspend () -> Unit) {
    kotlinx.coroutines.coroutineScope {
        launch { a() }
        launch { b() }
    }
}
