package com.hx.phonesync

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.hx.phonesync.sync.PhoneClipboardStore

object WidgetUpdater {
    fun updateAll(context: Context) {
        val mgr = AppWidgetManager.getInstance(context)
        val pushIntent = Intent(context, WidgetPushActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION
        }
        val pushPi = PendingIntent.getActivity(
            context,
            2001,
            pushIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(context, MainActivity::class.java)
        val openAppPi = PendingIntent.getActivity(
            context,
            2002,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 2x1 quick push widget
        val quickIds = mgr.getAppWidgetIds(ComponentName(context, QuickPushWidgetProvider::class.java))
        if (quickIds.isNotEmpty()) {
            val rv = RemoteViews(context.packageName, R.layout.widget_quick_push)
            rv.setOnClickPendingIntent(R.id.widgetQuickRoot, pushPi)
            mgr.updateAppWidget(quickIds, rv)
        }

        // 4x1 status + latest clip widget
        val statusIds = mgr.getAppWidgetIds(ComponentName(context, StatusPushWidgetProvider::class.java))
        if (statusIds.isNotEmpty()) {
            val status = PhoneSyncService.lastStatus
            val online = status.contains("已连接") || status.contains("mTLS") || status.contains("连接:")
            val latest = runCatching { PhoneClipboardStore(context).loadAll().firstOrNull()?.text }.getOrNull()

            val rv = RemoteViews(context.packageName, R.layout.widget_status_push)
            rv.setImageViewResource(
                R.id.widgetStatusDot,
                if (online) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
            )
            rv.setTextViewText(
                R.id.widgetStatusTitle,
                if (online) "PhoneSync · 已连接" else "PhoneSync · 未连接"
            )
            rv.setTextViewText(
                R.id.widgetLastClip,
                if (!latest.isNullOrBlank()) latest.replace('\n', ' ') else "点击右侧按钮推送当前剪贴板"
            )
            rv.setOnClickPendingIntent(R.id.widgetStatusRoot, openAppPi)
            rv.setOnClickPendingIntent(R.id.widgetPushBtn, pushPi)
            mgr.updateAppWidget(statusIds, rv)
        }
    }
}
