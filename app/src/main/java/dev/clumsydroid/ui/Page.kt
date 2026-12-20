package dev.clumsydroid.ui

import androidx.compose.ui.layout.Layout
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The screens besides the main one. The floating panel shows them inside itself. */
enum class Page { MAIN, TARGET, FILTER, NETWORK, CAPTURES, ABOUT }

/**
 * Frame of a sub-page: a BACK key, the title and optional keys, then scrolling content.
 * Full screen in the activity; [embedded] in the floating panel, where it keeps the panel's size.
 */
@Composable
fun PageFrame(
    title: String,
    onBack: (() -> Unit)?,
    embedded: Boolean,
    actions: @Composable RowScope.() -> Unit = {},
    scroll: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!embedded && onBack != null) BackHandler(onBack = onBack)
    // A page without BACK is a tab: the bottom bar below it takes the bottom inset.
    val insets = if (onBack == null) WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    else WindowInsets.safeDrawing
    val outer = if (embedded) Modifier.fillMaxWidth()
    else Modifier.fillMaxSize().background(Hw.Background).windowInsetsPadding(insets).imePadding()
    val scrollState = rememberScrollState()
    if (onBack == null && !embedded && scroll) ReportToNavBar(scrollState)
    Column(outer) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = if (embedded) 0.dp else 10.dp, vertical = 8.dp)
                .heightIn(min = 30.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onBack != null) {
                HwKey("BACK", false, onBack, led = false, fontSize = 10.sp, hPad = 10.dp)
                Spacer(Modifier.width(4.dp))
            } else Spacer(Modifier.width(4.dp))
            Text(title, color = Hw.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            actions()
        }
        Column(
            (if (embedded) Modifier.fillMaxWidth().heightIn(max = 470.dp) else Modifier.fillMaxSize())
                .then(if (scroll) Modifier.verticalScroll(scrollState) else Modifier)
                .padding(bottom = if (scroll) 12.dp else 0.dp)
                // a tab ends above the floating bar
                .padding(bottom = if (onBack == null && !embedded) LocalNavBarInset.current else 0.dp),
            content = content,
        )
    }
}

/** A heading with an optional note, above a group or on its own. */
@Composable
fun PageSection(text: String, note: String? = null) {
    Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 6.dp)) {
        Text(text.uppercase(), style = Hw.Label.copy(fontWeight = FontWeight.Bold))
        if (note != null) {
            Spacer(Modifier.height(2.dp))
            Text(note, style = Hw.Label.copy(fontSize = 11.sp, letterSpacing = 0.2.sp, lineHeight = 15.sp))
        }
    }
}

/**
 * A titled card: each child (a row, a form, a row of keys) is one item, separated from the
 * next by a thin line. Keeps a long page readable as a few blocks.
 */
@Composable
fun PageGroup(title: String?, note: String? = null, content: @Composable () -> Unit) {
    if (title != null) PageSection(title, note)
    else Spacer(Modifier.height(10.dp))
    val shape = RoundedCornerShape(12.dp)
    val line = Hw.Divider.copy(alpha = 0.6f)
    val bounds = remember { IntArray(64) }
    var count by remember { mutableIntStateOf(0) }
    Layout(
        content = content,
        modifier = Modifier
            .padding(horizontal = 10.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(Hw.Panel)
            .border(1.dp, Hw.PanelEdge, shape)
            .drawWithContent {
                drawContent()
                val inset = 14.dp.toPx()
                for (i in 0 until count) {
                    val y = bounds[i].toFloat()
                    drawLine(line, Offset(inset, y), Offset(size.width, y), 1.dp.toPx())
                }
            },
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
            .filter { it.height > 0 }
        val h = placeables.sumOf { it.height }
        layout(constraints.maxWidth, h) {
            var y = 0
            var n = 0
            placeables.forEachIndexed { i, pl ->
                pl.placeRelative(0, y)
                y += pl.height
                if (i < placeables.lastIndex && n < bounds.size) bounds[n++] = y
            }
            count = n
        }
    }
}

/** One line of help inside a group, e.g. what to do while it is empty. */
@Composable
fun GroupNote(text: String) {
    Text(text, style = Hw.Label.copy(fontSize = 11.sp, letterSpacing = 0.2.sp, lineHeight = 15.sp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp))
}

/** One tappable row: title, a monospaced subtitle, an LED when selected, optional trailing keys. */
@Composable
fun ListRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: (() -> Unit)?,
    enabled: Boolean = true,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .then(if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier)
                .background(if (selected) Hw.LedOn.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = if (selected) Hw.Accent else if (enabled) Hw.Text else Hw.TextDim, fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = Hw.Label, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            if (selected && trailing == null) Led(true, size = 6.dp)
            trailing?.invoke(this)
        }
    }
}
