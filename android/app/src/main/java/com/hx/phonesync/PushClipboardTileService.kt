package com.hx.phonesync

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile in the notification shade.
 * Launches the translucent WidgetPushActivity so Android 10-17 grants brief window focus
 * to read the system clipboard reliably instead of returning null from a background service.
 */
class PushClipboardTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (com.hx.phonesync.sync.ConnectionStateStore.current.isOnline) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "推送剪贴板"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, WidgetPushActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this,
                101,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
