package com.hx.phonesync.xposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.hx.phonesync.DebugLog
import com.hx.phonesync.PhoneSyncService

/**
 * Receives clipboard text directly from system_server via our LSPosed hook.
 */
class XposedClipReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ClipboardHookEntry.ACTION_XPOSED_CLIP) return
        val enabled = context.getSharedPreferences("phonesync", Context.MODE_PRIVATE)
            .getBoolean("xposed_sync_enabled", true)
        if (!enabled) {
            DebugLog.log(context, "Xposed", "ignored (paused in settings)")
            return
        }
        val text = intent.getStringExtra(ClipboardHookEntry.EXTRA_TEXT).orEmpty()
        if (text.isEmpty()) return

        DebugLog.log(context, "Xposed", "received len=${text.length}")
        val svc = Intent(context, PhoneSyncService::class.java).apply {
            action = PhoneSyncService.ACTION_SEND_TEXT
            putExtra(PhoneSyncService.EXTRA_TEXT, text)
        }
        runCatching {
            ContextCompat.startForegroundService(context, svc)
        }.onFailure {
            DebugLog.log(context, "Xposed", "startService err=${it.message}")
        }
    }
}
