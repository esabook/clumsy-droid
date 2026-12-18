package dev.clumsydroid

import android.app.Application
import android.content.Context
import dev.clumsydroid.usage.Usage
import org.acra.ACRA
import org.acra.ReportField
import org.acra.config.httpSender
import org.acra.data.StringFormat
import org.acra.ktx.initAcra
import org.acra.sender.HttpSender

/**
 * Sets up opt-in crash reports (ACRA, to our own server) when the build has a usage server.
 * ACRA stays off until the user agrees; see Settings.setUsage and docs/privacy.md.
 */
class ClumsyApp : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        Usage.configure(BuildConfig.USAGE_URL, BuildConfig.USAGE_TOKEN)
        if (!Usage.available) return
        initAcra {
            buildConfigClass = BuildConfig::class.java
            reportFormat = StringFormat.JSON
            // Only what helps fix the crash: no logcat, no settings dump, no device ids.
            reportContent = listOf(
                ReportField.REPORT_ID, ReportField.APP_VERSION_CODE, ReportField.APP_VERSION_NAME,
                ReportField.ANDROID_VERSION, ReportField.BRAND, ReportField.PHONE_MODEL,
                ReportField.STACK_TRACE, ReportField.USER_APP_START_DATE, ReportField.USER_CRASH_DATE,
                ReportField.CUSTOM_DATA,
            )
            httpSender {
                uri = BuildConfig.USAGE_URL + "/crash"
                basicAuthLogin = "clumsy"
                basicAuthPassword = BuildConfig.USAGE_TOKEN
                httpMethod = HttpSender.Method.POST
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Usage.available && ACRA.isACRASenderServiceProcess()) return
        Settings.load(this)
    }
}
