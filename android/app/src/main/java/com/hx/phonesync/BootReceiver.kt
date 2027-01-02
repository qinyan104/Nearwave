package com.hx.phonesync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Restarts the background sync service automatically after phone reboot if already paired.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DebugLog.log(context, "Conn", "bootreceiver action=${intent.action}")
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("phonesync", Context.MODE_PRIVATE)
        if (prefs.getBoolean(com.hx.phonesync.sync.ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)) {
            DebugLog.log(context, "Conn", "boot auto-connect skipped (manual disconnect)")
            return
        }
        val pcIp = prefs.getString("pc_ip", "").orEmpty().trim()
        if (pcIp.isEmpty()) return
        val svc = Intent(context, PhoneSyncService::class.java).apply {
            action = PhoneSyncService.ACTION_START
            putExtra(PhoneSyncService.EXTRA_PC_IP, pcIp)
            putExtra(PhoneSyncService.EXTRA_TRIGGER, "boot")
        }
        ContextCompat.startForegroundService(context, svc)
    }
}
