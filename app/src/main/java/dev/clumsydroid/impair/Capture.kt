package dev.clumsydroid.impair

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the tunnel's packets to a .pcap file (raw IP link type, opens in Wireshark).
 * Packets are taken where the app meets the tunnel: outgoing ones as the app sent them (before
 * the functions), incoming ones as the app received them (after the functions). So a capture
 * shows the network the app experienced. Encrypted traffic stays encrypted.
 *
 * This object names the file, writes its header and keeps the state the UI shows; the packets
 * are written by the engine (see [Recorder]), which appends to the file. A recording started
 * before the tunnel is up waits for it, and one kept over a restart goes on in the same file.
 */
object Capture {
    class Recording(val file: File, val packets: Long, val bytes: Long)

    /** Where packets are recorded: the running tunnel (RustTunnel). */
    interface Recorder {
        fun startRecording(file: File)
        /** Returns once the file is complete on disk. */
        fun stopRecording()
    }

    private const val SNAPLEN = 65535
    private const val TAG = "Capture"

    private val _state = MutableStateFlow<Recording?>(null)
    val state: StateFlow<Recording?> = _state

    private val _finished = MutableStateFlow(0)
    /** Goes up each time a file is complete on disk. */
    val finished: StateFlow<Int> = _finished

    /** Set by the tunnel while it runs. */
    @Volatile
    var recorder: Recorder? = null

    fun dir(filesDir: File) = File(filesDir, "captures").apply { mkdirs() }

    /** Saved captures, newest first. */
    fun list(filesDir: File): List<File> =
        dir(filesDir).listFiles { f -> f.name.endsWith(".pcap") }.orEmpty().sortedByDescending { it.lastModified() }

    /** Starts a new file (ending any recording). */
    @Synchronized
    fun start(filesDir: File): File {
        dev.clumsydroid.usage.Usage.event("capture")
        stop()
        val name = "clumsy-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".pcap"
        val file = File(dir(filesDir), name)
        try {
            file.writeBytes(header())
        } catch (e: Exception) {
            Log.e(TAG, "cannot create $file", e)
        }
        _state.value = Recording(file, 0, file.length())
        recorder?.startRecording(file)
        return file
    }

    /** Ends the recording; the file is complete when this returns. */
    @Synchronized
    fun stop() {
        val r = _state.value ?: return
        _state.value = null
        try {
            recorder?.stopRecording()
        } catch (e: Exception) {
            Log.w(TAG, "stopping the recording", e)
        }
        _finished.update { it + 1 }
        Log.i(TAG, "saved ${r.file.name}")
    }

    /** From the tunnel: how far the recording is. */
    fun progress(file: File, packets: Long, bytes: Long) {
        synchronized(this) {
            if (_state.value?.file == file) _state.value = Recording(file, packets, bytes)
        }
    }

    /** From the tunnel: the recording ended on its own (100 MB reached, or the disk failed). */
    fun ended(file: File) {
        synchronized(this) {
            if (_state.value?.file != file) return
            _state.value = null
        }
        _finished.update { it + 1 }
    }

    /** pcap global header: little endian, microseconds, v2.4, LINKTYPE_RAW (101). */
    fun header(): ByteArray = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putInt(0).putInt(0).putInt(SNAPLEN).putInt(101)
        .array()
}
