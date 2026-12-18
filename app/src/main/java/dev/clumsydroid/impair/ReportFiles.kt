package dev.clumsydroid.impair

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Saved HTML reports, one per VPN session, in files/reports. */
object ReportFiles {
    /** Older reports than the newest this many are deleted when a new one is saved. */
    const val KEEP = 50

    private val _saved = MutableStateFlow(0)
    /** Goes up each time a report is written, so lists can refresh. */
    val saved: StateFlow<Int> = _saved

    fun dir(filesDir: File) = File(filesDir, "reports").apply { mkdirs() }

    /** Saved reports, newest first. */
    fun list(filesDir: File): List<File> =
        dir(filesDir).listFiles { f -> f.name.endsWith(".html") }.orEmpty().sortedByDescending { it.name }

    /** Renders and writes [data] on its own thread; old reports past [KEEP] are deleted. */
    fun saveAsync(filesDir: File, data: Report.Data) {
        Thread({
            try {
                save(filesDir, data)
            } catch (e: Exception) {
                Log.e("Report", "saving the report failed", e)
            }
        }, "clumsy-report-save").start()
    }

    fun save(filesDir: File, data: Report.Data): File {
        val f = File(dir(filesDir), ReportHtml.fileName(data.meta.startedAt))
        val tmp = File(f.path + ".tmp")
        tmp.writeText(ReportHtml.render(data))
        tmp.renameTo(f)
        list(filesDir).drop(KEEP).forEach { it.delete() }
        _saved.value += 1
        return f
    }
}
