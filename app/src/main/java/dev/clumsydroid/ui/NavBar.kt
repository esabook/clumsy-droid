package dev.clumsydroid.ui

import androidx.compose.foundation.Canvas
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
 * Bottom bar after the Claude app's: icons only, the current one on a pill. A dot marks a
 * running VPN (Clumsy) and a recording in progress (Traffic).
 */
@Composable
fun NavBar(tab: Tab, onTab: (Tab) -> Unit, running: Boolean, recording: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Hw.Background)
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (t in Tab.entries) {
            val on = t == tab
            val tint = if (on) Hw.Text else Hw.TextDim
            Box(
                Modifier
                    .size(width = 64.dp, height = 44.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(if (on) Hw.Key else Color.Transparent)
                    .clickable { onTab(t) }
                    .semantics {
                        contentDescription = t.label
                        selected = on
                        role = Role.Tab
                    },
                contentAlignment = Alignment.Center,
            ) {
                NavIcon(t, tint)
                val dot = when (t) {
                    Tab.HOME -> if (running) Hw.LedOn else null
                    Tab.TRAFFIC -> if (recording) Hw.Danger else null
                    else -> null
                }
                if (dot != null) {
                    Box(Modifier.align(Alignment.Center).offset(x = 13.dp, y = (-10).dp).size(7.dp).background(dot, CircleShape))
                }
            }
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
