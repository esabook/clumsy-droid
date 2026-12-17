package dev.clumsydroid.impair

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * Records the tunnel's packets to a .pcap file (raw IP link type, opens in Wireshark).
 * Packets are taken where the app meets the tunnel: outgoing ones as the app sent them (before
 * the functions), incoming ones as the app received them (after the functions). So a capture
 * shows the network the app experienced. Encrypted traffic stays encrypted.
 */
object Capture {
    class Recording(val file: File, val packets: Long, val bytes: Long)

    private const val MAX_BYTES = 100L * 1024 * 1024
    private const val SNAPLEN = 65535
    private const val TAG = "Capture"

    private val _state = MutableStateFlow<Recording?>(null)
    val state: StateFlow<Recording?> = _state

    private val queue = LinkedBlockingQueue<Pair<Long, ByteArray>>(20_000)
    private val END = 0L to ByteArray(0)
    @Volatile
    private var writer: Thread? = null

    fun dir(filesDir: File) = File(filesDir, "captures").apply { mkdirs() }

    /** Saved captures, newest first. */
    fun list(filesDir: File): List<File> =
        dir(filesDir).listFiles { f -> f.name.endsWith(".pcap") }.orEmpty().sortedByDescending { it.lastModified() }

    @Synchronized
    fun start(filesDir: File): File {
        stop()
        val name = "clumsy-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".pcap"
        val file = File(dir(filesDir), name)
        queue.clear()
        _state.value = Recording(file, 0, 0)
        writer = Thread({ write(file) }, "clumsy-capture").also { it.start() }
        return file
    }

    @Synchronized
    fun stop() {
        val w = writer ?: return
        writer = null
        queue.put(END)
        w.join(2000)
    }

    /** Called by the tunnel for every packet; cheap when not recording. */
    fun record(data: ByteArray) {
        if (writer == null) return
        if (!queue.offer(System.currentTimeMillis() * 1000 + (System.nanoTime() / 1000) % 1000 to data)) {
            Log.w(TAG, "capture queue full, packet skipped")
        }
    }

    private fun write(file: File) {
        var packets = 0L
        var bytes = 24L
        try {
            BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { out ->
                out.write(header())
                while (true) {
                    val (micros, data) = queue.take()
                    if (data.isEmpty() && micros == 0L) break
                    val rec = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .putInt((micros / 1_000_000).toInt()).putInt((micros % 1_000_000).toInt())
                        .putInt(minOf(data.size, SNAPLEN)).putInt(data.size)
                    out.write(rec.array())
                    out.write(data, 0, minOf(data.size, SNAPLEN))
                    packets++
                    bytes += 16 + minOf(data.size, SNAPLEN)
                    if (packets % 64 == 0L || queue.isEmpty()) _state.value = Recording(file, packets, bytes)
                    if (bytes >= MAX_BYTES) break
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "capture failed", e)
        } finally {
            synchronized(this) { if (Thread.currentThread() == writer) writer = null }
            _state.value = null
        }
    }

    /** pcap global header: little endian, microseconds, v2.4, LINKTYPE_RAW (101). */
    fun header(): ByteArray = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putInt(0).putInt(0).putInt(SNAPLEN).putInt(101)
        .array()
}
