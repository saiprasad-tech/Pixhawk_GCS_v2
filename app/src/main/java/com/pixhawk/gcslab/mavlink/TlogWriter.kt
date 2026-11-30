package com.pixhawk.gcslab.mavlink

import android.content.Context
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes the standard telemetry-log format used by Mission Planner and QGroundControl:
 * each frame is prefixed with a big-endian 64-bit Unix timestamp in microseconds.
 * Open the files later in Mission Planner (Telemetry Logs > Tlog > Graph) or MAVExplorer.
 */
class TlogWriter private constructor(val file: File) {
    private val out = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
    private val stamp = ByteBuffer.allocate(8)
    private var closed = false

    @Synchronized
    fun write(frame: ByteArray) {
        if (closed) return
        stamp.clear()
        stamp.putLong(System.currentTimeMillis() * 1000L)
        out.write(stamp.array())
        out.write(frame)
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        runCatching { out.flush(); out.close() }
        if (file.length() == 0L) file.delete()
    }

    companion object {
        fun directory(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "tlogs").apply { mkdirs() }

        fun create(dir: File): TlogWriter {
            dir.mkdirs()
            val name = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()) + ".tlog"
            return TlogWriter(File(dir, name))
        }
    }
}
