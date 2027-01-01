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
            event.text.forEach { if (it != null) append(it).append(' ') }
            event.contentDescription?.let { append(it).append(' ') }
            // Some apps (e.g., QQ) leave event.text empty on custom popup menu buttons
            // and only expose the label on event.source or a direct child.
            if (isEmpty() && (
                    event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                        event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    )
            ) {
                runCatching {
                    val src = event.source ?: return@runCatching
                    try {
                        src.text?.let { append(it).append(' ') }
                        src.contentDescription?.let { append(it).append(' ') }
                        if (isEmpty()) {
                            val count = src.childCount.coerceAtMost(4)
                            for (i in 0 until count) {
                                val child = src.getChild(i) ?: continue
                                try {
                                    child.text?.let { append(it).append(' ') }
                                    child.contentDescription?.let { append(it).append(' ') }
                                } finally {
                                    @Suppress("DEPRECATION")
                                    child.recycle()
                                }
                            }
                        }
                    } finally {
                        @Suppress("DEPRECATION")
                        src.recycle()
                    }
                }
            }
        }.trim().lowercase()
        if (joined.isEmpty()) return

        @Suppress("DEPRECATION")
        val reason = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (COPY_CLICK_KEYWORDS.any { joined.contains(it) }) "click" else null
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> {
                if (COPY_TOAST_KEYWORDS.any { joined.contains(it) }) "toast" else null
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // Only match unambiguous completion phrases so merely opening a menu never triggers.
                if (COPY_TOAST_KEYWORDS.any { joined.contains(it) }) "banner" else null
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
