package com.hx.phonesync.sync

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import com.hx.phonesync.DebugLog
import com.hx.phonesync.WidgetPushActivity

/**
 * Zero-Root, zero-Shizuku, zero-IClipboard-hook clipboard detector.
 *
 * Watches only lightweight UI click/toast events for copy actions ("复制" / "Copy" / "已复制"),
 * then briefly launches our invisible WidgetPushActivity (needs SYSTEM_ALERT_WINDOW on Android 10+)
 * to perform a completely legitimate foreground ClipboardManager.getPrimaryClip() read.
 */
class ClipboardAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var isRunning: Boolean = false

        private val COPY_CLICK_KEYWORDS = listOf(
            "复制", "拷贝", "剪切", "copy", "cut"
        )
        private val COPY_TOAST_KEYWORDS = listOf(
            "已复制", "复制成功", "已拷贝", "已剪切", "copied", "copied to clipboard"
        )

        fun isEnabledInSettings(context: Context): Boolean {
            val expected = "${context.packageName}/${ClipboardAccessibilityService::class.java.name}"
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                if (splitter.next().equals(expected, ignoreCase = true)) return true
            }
            return false
        }

        fun canDrawOverlays(context: Context): Boolean {
            return Settings.canDrawOverlays(context)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastTriggerMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        DebugLog.log(this, "A11y", "connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val prefs = getSharedPreferences("phonesync", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("a11y_sync_enabled", true)) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return

        val joined = buildString {
            event.text?.forEach { if (it != null) append(it).append(' ') }
            event.contentDescription?.let { append(it) }
        }.trim().lowercase()
        if (joined.isEmpty()) return

        val reason = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (COPY_CLICK_KEYWORDS.any { joined.contains(it) }) "click" else null
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                if (COPY_TOAST_KEYWORDS.any { joined.contains(it) }) "toast" else null
            }
            else -> null
        } ?: return

        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < 700L) return
        lastTriggerMs = now

        DebugLog.log(this, "A11y", "trigger=$reason pkg=$pkg")
        handler.postDelayed({
            runCatching {
                val intent = Intent(this, WidgetPushActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
                    putExtra(WidgetPushActivity.EXTRA_SILENT, true)
                }
                startActivity(intent)
                DebugLog.log(this, "A11y", "launched silent FocusRead")
            }.onFailure { err ->
                DebugLog.log(this, "A11y", "launch err=${err.javaClass.simpleName}: ${err.message}")
            }
        }, 180L)
    }

    override fun onInterrupt() {
        DebugLog.log(this, "A11y", "interrupted")
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        DebugLog.log(this, "A11y", "destroyed")
        super.onDestroy()
    }
}
