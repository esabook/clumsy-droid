package dev.clumsydroid

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.impair.ReportFiles
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only access to captures and reports for `adb shell` (guarded by android.permission.DUMP,
 * which only the shell holds), so they can be pulled from a release build without run-as:
 *
 *     adb shell content query --uri content://dev.clumsydroid.shell/captures
 *     adb exec-out content read --uri content://dev.clumsydroid.shell/captures/<file>.pcap > app.pcap
 */
class ShellFiles : ContentProvider() {
    override fun onCreate() = true

    private fun folder(uri: Uri): List<File>? {
        val files = context?.filesDir ?: return null
        return when (uri.pathSegments.firstOrNull()) {
            "captures" -> Capture.list(files)
            "reports" -> ReportFiles.list(files)
            else -> null
        }
    }

    /** The file a URI names: only a bare name from the listed folder, nothing else. */
    private fun file(uri: Uri): File {
        val seg = uri.pathSegments
        if (seg.size != 2) throw FileNotFoundException("use content://${uri.authority}/captures/<file>")
        return folder(uri)?.firstOrNull { it.name == seg[1] } ?: throw FileNotFoundException("no such file: ${seg[1]}")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                       sortOrder: String?): Cursor? {
        if (uri.pathSegments.size != 1) return null
        val list = folder(uri) ?: return null
        return MatrixCursor(arrayOf("name", "size", "modified")).apply {
            for (f in list) addRow(arrayOf<Any>(f.name, f.length(), f.lastModified()))
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = when {
        uri.lastPathSegment?.endsWith(".pcap") == true -> "application/vnd.tcpdump.pcap"
        uri.lastPathSegment?.endsWith(".html") == true -> "text/html"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("read-only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("read-only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("read-only")
}
