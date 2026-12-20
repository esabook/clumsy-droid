package dev.clumsydroid.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.clumsydroid.BuildConfig
import dev.clumsydroid.R
import dev.clumsydroid.Settings
import dev.clumsydroid.usage.Usage
import java.util.Locale

const val REPO_URL = "https://github.com/esabook/clumsy-droid"

/** A page of the docs on GitHub, in Indonesian when the phone is. */
fun docUrl(name: String): String {
    val id = Locale.getDefault().language.let { it == "in" || it == "id" }
    return "$REPO_URL/blob/main/docs/$name${if (id) ".id" else ""}.md"
}

/** Opens [url] in the browser; without one, shows it so it can be typed elsewhere. */
fun openUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        TopToast.show(url, ToastType.INFO)
    }
}

/**
 * About & help, from the help key next to START / STOP: the version, the docs, and where to get
 * updates, report a problem or read the licenses. Every link opens GitHub in the browser.
 */
@Composable
fun AboutPage(onBack: () -> Unit) {
    val context = LocalContext.current
    PageFrame("About & help", onBack, embedded = false) {
        // The app: icon, name, what it does, version.
        Column(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.size(72.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF1A1E25)),
                contentAlignment = Alignment.Center,
            ) {
                Image(painterResource(R.drawable.ic_launcher_fg), contentDescription = null, Modifier.size(108.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text("Clumsy", color = Hw.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "Makes an app's network worse, on purpose: lag, drop, throttle, duplicate, reorder, " +
                    "tamper, reset and bandwidth, without root.",
                style = Hw.Label.copy(fontSize = 12.sp, lineHeight = 16.sp),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", style = Hw.Counter)
        }

        PageGroup("Help") {
            AboutRow(HwIcon.BOOK, "Manual", "Terms, every function, presets, scenarios, capture, reports") {
                openUrl(context, docUrl("manual"))
            }
            AboutRow(HwIcon.FUNNEL, "Filter syntax", "Narrow the impairments to one server, port or protocol") {
                openUrl(context, docUrl("filter"))
            }
            AboutRow(HwIcon.TERMINAL, "AI agents & adb control", "Drive Clumsy from a script, a test or an AI agent") {
                openUrl(context, docUrl("automation"))
            }
            AboutRow(HwIcon.CIRCLE_HELP, "FAQ", "Common questions and problems") {
                openUrl(context, docUrl("faq"))
            }
            AboutRow(HwIcon.INFO, "How it works", "Architecture, differences from clumsy, limitations") {
                openUrl(context, docUrl("how-it-works"))
            }
        }

        PageGroup("About and support") {
            AboutRow(HwIcon.DOWNLOAD, "Get updates", "The latest release on GitHub; Obtainium can follow it for you") {
                openUrl(context, "$REPO_URL/releases/latest")
            }
            AboutRow(HwIcon.GITHUB, "Source code", "github.com/esabook/clumsy-droid") {
                openUrl(context, REPO_URL)
            }
            AboutRow(HwIcon.BUG, "Report a problem", "Open an issue: what you did, what happened, the version above") {
                openUrl(context, "$REPO_URL/issues/new")
            }
            AboutRow(HwIcon.SHIELD, "Privacy", "What the opt-in usage data holds, and what is never sent") {
                openUrl(context, docUrl("privacy"))
            }
            if (Usage.available) {
                val usage by Usage.consent.collectAsState()
                val toggle = { Settings.setUsage(context, usage != true) }
                AboutRow(HwIcon.ACTIVITY, "Improvement program",
                    "Shares crash reports and session summaries with the developer to help make Clumsy better" +
                        if (usage == true) "" else " · off",
                    trailing = { HwSwitch(usage == true, false, "Improvement program", toggle) }, onClick = toggle)
            }
            AboutRow(HwIcon.SCALE, "Licenses", "GPL-3.0 · ProxyPin (Apache-2.0) · clumsy (MIT) · Lucide (ISC)") {
                openUrl(context, "$REPO_URL/blob/main/NOTICE")
            }
        }

        Text(
            "Based on the idea and behaviour of clumsy by Chen Tao.",
            style = Hw.Label.copy(fontSize = 11.sp),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
        )
    }
}

/** One entry: an icon, title and subtitle, and a chevron (or [trailing], e.g. a switch). */
@Composable
private fun AboutRow(
    icon: HwIcon,
    title: String,
    subtitle: String,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        HwGlyph(icon, Hw.Accent, 22.dp)
        Column(Modifier.weight(1f)) {
            Text(title, color = Hw.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, style = Hw.Label.copy(fontSize = 11.sp, lineHeight = 15.sp))
        }
        if (trailing != null) trailing() else HwGlyph(HwIcon.CHEVRON_RIGHT, Hw.TextDim, 18.dp)
    }
}
