package com.hx.phonesync

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.hx.phonesync.sync.Hashing
import com.hx.phonesync.sync.SilentReadDedup

/**
 * Transparent zero-UI trampoline activity used by home-screen widgets, the Quick Settings tile and
 * the accessibility detector. Android 10+ requires brief window focus to read the system clipboard
 * cleanly, so we take focus for a few dozen milliseconds and hand the text to PhoneSyncService.
 */
class WidgetPushActivity : Activity() {
    companion object {
        const val EXTRA_SILENT = "silent"
        private const val PREFS = "phonesync"
        private const val KEY_LAST_READ_HASH = "last_focus_read_hash"
    }

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val silent = intent?.getBooleanExtra(EXTRA_SILENT, false) == true
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = runCatching {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")

        if (text.isNotEmpty()) {
            val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val dedup = SilentReadDedup(prefs.getString(KEY_LAST_READ_HASH, ""))
            // Silent reads happen on every unlock, so skip anything we already pushed.
            // Manual pushes (tile, widget, share) always go through.
            if (!dedup.shouldPush(text, silent)) {
                DebugLog.log(this, "FocusRead", "silent skip (unchanged) len=${text.length}")
                finishNow()
                return
            }
            prefs.edit().putString(KEY_LAST_READ_HASH, Hashing.sha256Hex(text)).apply()

            DebugLog.log(this, "FocusRead", "silent=$silent len=${text.length}")
            val svc = Intent(this, PhoneSyncService::class.java).apply {
                action = PhoneSyncService.ACTION_SEND_TEXT
                putExtra(PhoneSyncService.EXTRA_TEXT, text)
            }
            runCatching { ContextCompat.startForegroundService(this, svc) }
            if (!silent) {
                Toast.makeText(
                    this,
                    if (PhoneSyncService.isOnline) "已推送到电脑" else "未连接电脑，已暂存本地",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            DebugLog.log(this, "FocusRead", "silent=$silent empty")
            if (!silent) {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            }
        }
        finishNow()
    }

    private fun finishNow() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
