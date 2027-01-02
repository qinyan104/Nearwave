package com.hx.phonesync

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-safe file-backed logger with rolling tail retention (never wipes to empty)
 * because some ported ROMs disable or suppress logcat output.
 */
object DebugLog {
    private const val MAX_BYTES = 256 * 1024L
    private const val KEEP_BYTES = 64 * 1024
    private val lock = Any()

    /** Last [maxLines] log lines written under [tag], newest last. */
    fun tail(context: Context, tag: String, maxLines: Int): List<String> = synchronized(lock) {
        runCatching {
            val f = File(context.filesDir, "debug.log")
            if (!f.exists()) return emptyList()
            f.readLines().filter { it.contains(" $tag: ") }.takeLast(maxLines)
        }.getOrDefault(emptyList())
    }

    fun log(context: Context, tag: String, msg: String) = synchronized(lock) {
        runCatching {
            val f = File(context.filesDir, "debug.log")
            if (f.exists() && f.length() > MAX_BYTES) {
                val allBytes = f.readBytes()
                val start = (allBytes.size - KEEP_BYTES).coerceAtLeast(0)
                // Align to the next newline so the oldest retained line stays intact.
                var aligned = start
                while (aligned < allBytes.size && allBytes[aligned] != '\n'.code.toByte()) {
                    aligned++
                }
                val sliceStart = if (aligned + 1 < allBytes.size) aligned + 1 else start
                f.writeBytes(allBytes.copyOfRange(sliceStart, allBytes.size))
            }
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            f.appendText("[$ts] $tag: $msg\n")
        }
        Unit
    }
}
