package dev.clumsydroid.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

const val PRIVACY_URL = "https://github.com/esabook/clumsy-droid/blob/main/docs/privacy.md"

/** What usage data holds, in the words of docs/privacy.md. */
const val USAGE_SUMMARY = "When you stop the VPN, Clumsy sends a summary of the session."

/** The opt-in usage data's name in the app, as Firefox words its own. */
const val IMPROVEMENT_PROGRAM = "Improvement program"

/** What taking part means, in one sentence. */
const val IMPROVEMENT_TEXT = "Shares crash reports and session summaries with the developer to help make Clumsy better"

/**
 * Asked once, on first start, when the build has a usage server. Both answers are one tap, and
 * the dialog cannot be dismissed without one; the choice can be changed later in Profiles.
 */
@Composable
fun UsageConsentDialog(onAnswer: (Boolean) -> Unit) {
    val context = LocalContext.current
    Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Column(
            Modifier.fillMaxWidth().background(Hw.Panel, RoundedCornerShape(14.dp))
                .border(1.dp, Hw.PanelEdge, RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Join the improvement program?", color = Hw.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("$IMPROVEMENT_TEXT, so the next work goes where it helps: " +
                "web, email, UDP, scenarios or repeating actions.", color = Hw.Text, fontSize = 14.sp)
            Text(USAGE_SUMMARY, color = Hw.TextDim, fontSize = 13.sp)
            Text("What is sent, exactly", color = Hw.Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL))) }
                }.padding(vertical = 4.dp))
            Text("Off unless you agree. Change it any time under Profiles → $IMPROVEMENT_PROGRAM, or in About & help.", color = Hw.TextDim, fontSize = 12.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
                HwKey("NO THANKS", false, { onAnswer(false) }, led = false, fontSize = 11.sp, hPad = 14.dp, height = 36.dp)
                HwKey("SHARE", false, { onAnswer(true) }, led = false, fontSize = 11.sp, hPad = 18.dp, height = 36.dp)
            }
        }
    }
}
