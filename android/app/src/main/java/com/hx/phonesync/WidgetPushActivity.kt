package com.hx.phonesync

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * Transparent zero-UI trampoline activity used by home-screen widgets and the Quick Settings tile.
 * Android 10+ requires brief window focus to read the system clipboard cleanly.
 */
class WidgetPushActivity : Activity() {
    companion object {
        const val EXTRA_SILENT = "silent"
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
        DebugLog.log(this, "FocusRead", "silent=$silent len=${text.length}")
        if (text.isNotEmpty()) {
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
        } else if (!silent) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
