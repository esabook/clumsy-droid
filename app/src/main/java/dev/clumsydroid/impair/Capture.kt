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
import java.util.concurrent.TimeUnit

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
    /** The counters on screen change at most this often, so recording does not redraw the UI per packet. */
    private const val STATE_EVERY_MS = 500L

    private val _state = MutableStateFlow<Recording?>(null)
    val state: StateFlow<Recording?> = _state

    private val _finished = MutableStateFlow(0)
    /** Goes up each time a file is complete on disk (its writer closed it). */
    val finished: StateFlow<Int> = _finished

    /** One recording: its own queue and writer thread, so a new one never waits for the last. */
    private class Session(val file: File) {
        val queue = LinkedBlockingQueue<Pair<Long, ByteArray>>(20_000)
        @Volatile var closed = false
    }

    @Volatile
    private var session: Session? = null

    fun dir(filesDir: File) = File(filesDir, "captures").apply { mkdirs() }

    /** Saved captures, newest first. */
    fun list(filesDir: File): List<File> =
        dir(filesDir).listFiles { f -> f.name.endsWith(".pcap") }.orEmpty().sortedByDescending { it.lastModified() }

    /** Starts a new file (ending any recording). Returns at once: the file is written on its own thread. */
    @Synchronized
    fun start(filesDir: File): File {
        dev.clumsydroid.usage.Usage.event("capture")
        stop()
        val name = "clumsy-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".pcap"
        val s = Session(File(dir(filesDir), name))
        session = s
        _state.value = Recording(s.file, 0, 0)
        Thread({ write(s) }, "clumsy-capture").start()
        return s.file
    }

    /** Ends the recording without waiting: the writer flushes what is queued and closes the file. */
    @Synchronized
    fun stop() {
        val s = session ?: return
        session = null
        s.closed = true
        _state.value = null
    }

    /** Called by the tunnel for every packet; cheap when not recording. */
    fun record(data: ByteArray) {
        val s = session ?: return
        if (!s.queue.offer(System.currentTimeMillis() * 1000 + (System.nanoTime() / 1000) % 1000 to data)) {
            Log.w(TAG, "capture queue full, packet skipped")
        }
    }

    private fun write(s: Session) {
        var packets = 0L
        var bytes = 24L
        var shownAt = 0L
        try {
            BufferedOutputStream(FileOutputStream(s.file), 64 * 1024).use { out ->
                out.write(header())
                val rec = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                while (bytes < MAX_BYTES) {
                    val item = s.queue.poll(200, TimeUnit.MILLISECONDS)
                    if (item == null) {
                        if (s.closed) break else continue
                    }
                    val (micros, data) = item
                    val len = minOf(data.size, SNAPLEN)
                    rec.clear()
                    rec.putInt((micros / 1_000_000).toInt()).putInt((micros % 1_000_000).toInt())
                        .putInt(len).putInt(data.size)
                    out.write(rec.array())
                    out.write(data, 0, len)
                    packets++
                    bytes += 16 + len
                    val now = System.currentTimeMillis()
                    if (now - shownAt >= STATE_EVERY_MS && session === s) {
                        shownAt = now
                        _state.value = Recording(s.file, packets, bytes)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "capture failed", e)
        } finally {
            synchronized(this) {
                if (session === s) {
                    session = null
                    _state.value = null
                }
            }
            _finished.value += 1
        }
    }

    /** pcap global header: little endian, microseconds, v2.4, LINKTYPE_RAW (101). */
    fun header(): ByteArray = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putInt(0).putInt(0).putInt(SNAPLEN).putInt(101)
        .array()
}
