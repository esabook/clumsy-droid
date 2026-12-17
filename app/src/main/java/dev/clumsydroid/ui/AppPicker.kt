package dev.clumsydroid.ui

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

data class AppEntry(val label: String, val pkg: String, val system: Boolean)

/** Every installed app that may use the network (has INTERNET), user apps first. */
fun networkApps(c: Context): List<AppEntry> {
    val pm = c.packageManager
    return pm.getInstalledApplications(0)
        .asSequence()
        .filter { it.packageName != c.packageName }
        .filter { pm.checkPermission(Manifest.permission.INTERNET, it.packageName) == PackageManager.PERMISSION_GRANTED }
        .map {
            AppEntry(
                label = it.loadLabel(pm).toString(),
                pkg = it.packageName,
                system = it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
            )
        }
        .sortedWith(compareBy<AppEntry>({ it.system }, { it.label.lowercase() }))
        .toList()
}

private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

@Composable
fun AppIcon(pkg: String, size: Int = 36) {
    val context = LocalContext.current
    val icon by produceState(iconCache[pkg], pkg) {
        if (value == null) value = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap()
                    .also { iconCache[pkg] = it }
            }.getOrNull()
        }
    }
    val bmp = icon
    if (bmp != null) Image(bmp, null, Modifier.size(size.dp))
    else Box(Modifier.size(size.dp).background(Hw.Field, RoundedCornerShape(8.dp)))
}

/** Full-screen target picker: search by name or package; "All apps" first. */
@Composable
fun AppPickerScreen(apps: List<AppEntry>?, current: String?, onPick: (String?) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    var query by remember { mutableStateOf("") }
    val q = query.trim().lowercase()
    val shown = remember(apps, q) {
        apps.orEmpty().filter { q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q) }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Hw.Background)
            .safeDrawingPadding()
            .imePadding()
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HwKey("BACK", false, onClose, led = false, fontSize = 10.sp, hPad = 10.dp)
            Spacer(Modifier.width(12.dp))
            Text("Target app", color = Hw.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }

        // Search
        Box(
            Modifier
                .padding(horizontal = 10.dp)
                .fillMaxWidth()
                .height(38.dp)
                .background(Hw.Field, RoundedCornerShape(8.dp))
                .border(1.dp, Hw.PanelEdge, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) Text("Search name or package", style = Hw.Value.copy(color = Hw.TextDim))
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = Hw.Value.copy(fontSize = 13.sp),
                cursorBrush = SolidColor(Hw.Accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(8.dp))

        if (apps == null) {
            Text("Loading apps…", style = Hw.Label, modifier = Modifier.padding(16.dp))
            return@Column
        }

        LazyColumn(Modifier.fillMaxSize()) {
            if (q.isEmpty()) {
                item("__all") {
                    PickerRow(
                        selected = current == null,
                        onClick = { onPick(null) },
                        icon = {
                            Box(
                                Modifier.size(36.dp).background(Hw.Key, RoundedCornerShape(8.dp)),
                                contentAlignment = Alignment.Center,
                            ) { Text("*", color = Hw.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                        },
                        title = "All apps",
                        subtitle = "every app except clumsy-droid",
                        tag = null,
                    )
                }
            }
            items(shown, key = { it.pkg }) { app ->
                PickerRow(
                    selected = app.pkg == current,
                    onClick = { onPick(app.pkg) },
                    icon = { AppIcon(app.pkg) },
                    title = app.label,
                    subtitle = app.pkg,
                    tag = if (app.system) "SYSTEM" else null,
                )
            }
            if (shown.isEmpty()) {
                item("__none") { Text("No app matches \"$query\"", style = Hw.Label, modifier = Modifier.padding(16.dp)) }
            }
        }
    }
}

@Composable
private fun PickerRow(
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
    title: String,
    subtitle: String,
    tag: String?,
) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .background(if (selected) Hw.LedOn.copy(alpha = 0.08f) else Hw.Background)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            icon()
            Column(Modifier.weight(1f)) {
                Text(title, color = if (selected) Hw.Accent else Hw.Text, fontSize = 14.sp,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = Hw.Label.copy(fontFamily = Hw.Mono, fontSize = 11.sp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (tag != null) {
                Text(
                    tag,
                    color = Hw.TextDim,
                    fontSize = 9.sp,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier
                        .border(1.dp, Hw.KeyEdge, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            if (selected) Led(true)
        }
        HorizontalDivider(color = Hw.Divider, thickness = 1.dp, modifier = Modifier.padding(start = 62.dp))
    }
}
