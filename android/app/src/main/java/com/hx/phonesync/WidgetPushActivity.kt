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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return

        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isNotEmpty()) {
            val svc = Intent(this, PhoneSyncService::class.java).apply {
                action = PhoneSyncService.ACTION_SEND_TEXT
                putExtra(PhoneSyncService.EXTRA_TEXT, text)
            }
            ContextCompat.startForegroundService(this, svc)
            Toast.makeText(
                this,
                if (PhoneSyncService.isOnline) "已推送到电脑" else "未连接电脑，已暂存本地",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
