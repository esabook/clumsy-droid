package dev.clumsydroid

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.webkit.WebView
import dev.clumsydroid.impair.ReportFiles
import java.io.File

/** Shows one saved HTML report (ReportFiles) full screen; Back closes it. */
class ReportActivity : Activity() {
    companion object {
        const val EXTRA_NAME = "name"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) dev.clumsydroid.usage.Usage.event("report_open")
        // Only a bare file name from our own reports folder.
        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.endsWith(".html") && '/' !in it }
        val file = name?.let { File(ReportFiles.dir(filesDir), it) }?.takeIf { it.isFile }
        if (file == null) { finish(); return }
        title = file.name
        val web = WebView(this).apply {
            // The report's charts are drawn by its own inline script; it loads nothing else.
            @Suppress("SetJavaScriptEnabled")
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        }
        setContentView(web)
        web.loadDataWithBaseURL(null, file.readText(), "text/html", "utf-8", null)
    }
}
