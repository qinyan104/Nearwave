package com.hx.phonesync

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * File-backed logger because some ported ROMs disable or suppress logcat output.
 */
object DebugLog {
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** Last [maxLines] log lines written under [tag], newest last. */
    fun tail(context: Context, tag: String, maxLines: Int): List<String> {
        return runCatching {
            val f = File(context.filesDir, "debug.log")
            if (!f.exists()) return emptyList()
            f.readLines().filter { it.contains(" $tag: ") }.takeLast(maxLines)
        }.getOrDefault(emptyList())
    }

    fun log(context: Context, tag: String, msg: String) {
        runCatching {
            val f = File(context.filesDir, "debug.log")
            if (f.length() > 128 * 1024) {
                f.writeText("")
            }
            f.appendText("[${fmt.format(Date())}] $tag: $msg\n")
        }
    }
}
