package com.hx.phonesync.sync

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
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
 * Two layers of trigger, both app-agnostic (no per-app adapters):
 *
 *  L1 — semantic hints: a click whose label says 复制/Copy, a Toast that says 已复制, or a banner text.
 *  L2 — structural hints: any UI click / popup-window change that happens within a few seconds after
 *       the user long-pressed to select text (TYPE_VIEW_TEXT_SELECTION_CHANGED). This catches apps
 *       that draw a fully custom copy menu with no accessible text at all (QQ-style), because the
 *       menu click still exists as an event even when its label is empty.
 *  L3 — catch-up (补采): on unlock, read once more. Anything missed live still lands a few seconds later.
 *
 * Every trigger ends the same way: briefly launch our invisible WidgetPushActivity, which is a
 * legitimate foreground window and therefore allowed to call ClipboardManager.getPrimaryClip().
 */
class ClipboardAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var isRunning: Boolean = false

        private val COPY_CLICK_KEYWORDS = listOf(
            "复制", "拷贝", "剪切", "copy", "cut"
        )
        private val COPY_TOAST_KEYWORDS = listOf(
            "已复制", "复制成功", "已拷贝", "复制完成", "拷贝成功",
            // 各家常换说法： 剪贴板 / 剪切板 / 粘贴板 （QQ「你已成功复制到粘贴板」、
            // 抖音「已复制到剪切板」、MIUI「已添加到剪贴板」、WPS「拷贝到剪贴板」）
            "剪贴板", "剪切板", "粘贴板",
            "copied", "copied to clipboard"
        )
        /**
         * Words that mean the toast is NOT a successful copy (failed, permission prompt, …).
         * A toast that mentions 复制 but also one of these is ignored.
         */
        private val COPY_NEGATIVE = listOf(
            "失败", "无法", "不能", "不可", "不支持", "禁止", "是否", "确认",
            "权限", "允许", "请", "想要", "已经复制过"
        )

        /** Exact labels of a copy menu item, used both on window-changed events and in the node tree. */
        private val COPY_MENU_LABELS = setOf("复制", "拷贝", "copy", "copy text", "复制文本")

        /** How long we keep watching a copy menu for it to close. */
        private const val MENU_WATCH_MAX_MS = 12_000L
        private const val MENU_POLL_MS = 250L

        /** How long after a text selection we still treat a click as "the user probably just copied". */
        private const val SELECTION_ARM_MS = 6_000L
        /** Minimum gap between two live triggers. */
        private const val TRIGGER_THROTTLE_MS = 700L
        /** Minimum gap between two catch-up reads. */
        private const val CATCHUP_THROTTLE_MS = 5_000L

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
    private var lastCatchupMs = 0L
    private var lastReadMs = 0L
    /** Deadline until which a click/popup is assumed to be the copy action that follows a selection. */
    private var selectionArmedUntil = 0L
    private var lastPkg = ""

    private val readRunnable = Runnable { launchSilentRead() }

    private var menuWatchDeadline = 0L
    private var menuWatchPkg = ""

    /**
     * Watches a copy menu until it closes, then reads the clipboard. Some apps (QQ) expose the menu
     * window and its labels but emit nothing at all when the item is tapped, so the disappearance of
     * the menu is the only available "copy happened" signal. Polling the node tree does not steal
     * focus, unlike the read itself.
     */
    private val menuWatchRunnable = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() > menuWatchDeadline) {
                DebugLog.log(this@ClipboardAccessibilityService, "A11y", "menu watch timeout")
                return
            }
            if (!isCopyMenuVisible()) {
                DebugLog.log(this@ClipboardAccessibilityService, "A11y", "menu closed")
                trigger("menu-closed", menuWatchPkg, 120L)
                return
            }
            handler.postDelayed(this, MENU_POLL_MS)
        }
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_USER_PRESENT -> catchup("unlock")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(unlockReceiver, filter)
            }
        }.onFailure { err ->
            DebugLog.log(this, "A11y", "receiver err=${err.javaClass.simpleName}: ${err.message}")
        }
        DebugLog.log(this, "A11y", "connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val prefs = getSharedPreferences("phonesync", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("a11y_sync_enabled", true)) return

        val pkg = event.packageName?.toString().orEmpty()
        val now = System.currentTimeMillis()

        // Opt-in raw event trace (pref: a11y_raw_log) for diagnosing apps that expose nothing.
        if (prefs.getBoolean("a11y_raw_log", false)) {
            val txt = event.text.joinToString("|") { it?.toString().orEmpty() }
            DebugLog.log(
                this, "Raw",
                "t=${event.eventType} pkg=$pkg cls=${event.className} " +
                    "desc=${event.contentDescription} txt=$txt sel=${event.fromIndex}-${event.toIndex}"
            )
        }

        // Keep tracking package changes even for our own app so returning from it counts as a switch.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg.isNotEmpty() && pkg != lastPkg) {
            val prev = lastPkg
            lastPkg = pkg
            if (prev.isNotEmpty() && pkg != packageName && prefs.getBoolean("a11y_catchup_switch", false)) {
                catchup("switch:$prev->$pkg")
            }
        }
        if (pkg == packageName) return

        // L2: a text selection means the user is about to copy. Arm the window, don't read yet —
        // the clipboard still holds the OLD value at this moment.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
            val from = event.fromIndex
            val to = event.toIndex
            if (from >= 0 && to > from) {
                selectionArmedUntil = now + SELECTION_ARM_MS
            }
            return
        }

        val joined = collectEventText(event).lowercase()

        val reason: String = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                when {
                    COPY_CLICK_KEYWORDS.any { joined.contains(it) } -> "click"
                    now < selectionArmedUntil -> "armed-click"
                    else -> null
                }
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> {
                if (looksLikeCopyToast(joined)) "toast" else null
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                when {
                    // Unambiguous completion phrases only, so merely opening a menu never triggers.
                    COPY_TOAST_KEYWORDS.any { joined.contains(it) } -> "banner"
                    // A window whose text advertises 复制 is the copy menu itself (QQ-style). We cannot
                    // read yet — the clipboard still holds the old value — and QQ emits no event when
                    // its menu item is tapped. So watch the menu instead: read the moment it closes.
                    hasCopyMenuLabel(joined) -> {
                        startMenuWatch(pkg)
                        null
                    }
                    now < selectionArmedUntil -> "armed-window"
                    else -> null
                }
            }
            else -> null
        } ?: return

        trigger(reason, pkg, 180L)
    }

    /**
     * True when a Toast / announcement reports a finished copy. Rather than enumerating every
     * vendor's wording (已复制 / 复制成功 / 已添加到剪贴板 / 你已成功复制到粘贴板 / copied…),
     * accept any short message that mentions 复制 / 拷贝 / copied or a clipboard word, and reject
     * the ones that are failures or permission prompts.
     */
    private fun looksLikeCopyToast(text: String): Boolean {
        if (text.isEmpty()) return false
        if (COPY_NEGATIVE.any { text.contains(it) }) return false
        if (COPY_TOAST_KEYWORDS.any { text.contains(it) }) return true
        return text.contains("复制") || text.contains("拷贝") || text.contains("copied")
    }

    /**
     * True when a window-changed event advertises a copy menu item. Event text joins the window's
     * labels, so we split it and require a whole label to match — a page merely containing the word
     * 复制 inside a sentence must not arm the watcher.
     */
    private fun hasCopyMenuLabel(joined: String): Boolean {
        return joined.split('|', ' ', ',', '，', '\n', '\t')
            .any { it.trim() in COPY_MENU_LABELS }
    }

    /** Fires the silent read after [delayMs], throttled so one copy never reads twice. */
    private fun trigger(reason: String, pkg: String, delayMs: Long) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < TRIGGER_THROTTLE_MS) return
        lastTriggerMs = now
        selectionArmedUntil = 0L
        stopMenuWatch()

        DebugLog.log(this, "A11y", "trigger=$reason pkg=$pkg")
        lastReadMs = now
        handler.removeCallbacks(readRunnable)
        handler.postDelayed(readRunnable, delayMs)
    }

    private fun startMenuWatch(pkg: String) {
        val now = System.currentTimeMillis()
        if (now < menuWatchDeadline) return // already watching this menu
        menuWatchDeadline = now + MENU_WATCH_MAX_MS
        menuWatchPkg = pkg
        DebugLog.log(this, "A11y", "menu watch start pkg=$pkg")
        handler.removeCallbacks(menuWatchRunnable)
        handler.postDelayed(menuWatchRunnable, MENU_POLL_MS)
    }

    private fun stopMenuWatch() {
        menuWatchDeadline = 0L
        handler.removeCallbacks(menuWatchRunnable)
    }

    private fun isCopyMenuVisible(): Boolean = runCatching {
        val root = rootInActiveWindow ?: return false
        try {
            subtreeHasCopyLabel(root, 0)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }.getOrDefault(false)

    private fun subtreeHasCopyLabel(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 6) return false
        val label = node.text?.toString()?.trim()?.lowercase().orEmpty()
        if (label.isNotEmpty() && label in COPY_MENU_LABELS) return true
        val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
        if (desc.isNotEmpty() && desc in COPY_MENU_LABELS) return true
        val count = node.childCount.coerceAtMost(16)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            val hit = try {
                subtreeHasCopyLabel(child, depth + 1)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
            if (hit) return true
        }
        return false
    }

    /** Reads text off the event, falling back to the source node / its direct children. */
    private fun collectEventText(event: AccessibilityEvent): String {
        val sb = StringBuilder()
        event.text.forEach { if (it != null) sb.append(it).append(' ') }
        event.contentDescription?.let { sb.append(it).append(' ') }
        // Some apps leave event.text empty on custom popup menu buttons and only expose the label
        // on event.source or a direct child.
        if (sb.isEmpty() && (
                event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                )
        ) {
            runCatching {
                val src = event.source ?: return@runCatching
                try {
                    src.text?.let { sb.append(it).append(' ') }
                    src.contentDescription?.let { sb.append(it).append(' ') }
                    if (sb.isEmpty()) {
                        val count = src.childCount.coerceAtMost(4)
                        for (i in 0 until count) {
                            val child = src.getChild(i) ?: continue
                            try {
                                child.text?.let { sb.append(it).append(' ') }
                                child.contentDescription?.let { sb.append(it).append(' ') }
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
        return sb.toString().trim()
    }

    /** L3: an unsolicited read, so anything the live triggers missed still gets picked up. */
    private fun catchup(reason: String) {
        val prefs = getSharedPreferences("phonesync", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("a11y_sync_enabled", true)) return
        if (!prefs.getBoolean("a11y_catchup_enabled", true)) return
        val now = System.currentTimeMillis()
        if (now - lastCatchupMs < CATCHUP_THROTTLE_MS) return
        lastCatchupMs = now
        lastReadMs = now
        DebugLog.log(this, "A11y", "catchup=$reason")
        handler.removeCallbacks(readRunnable)
        handler.postDelayed(readRunnable, 120L)
    }

    private fun launchSilentRead() {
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
    }

    override fun onInterrupt() {
        DebugLog.log(this, "A11y", "interrupted")
    }

    override fun onDestroy() {
        isRunning = false
        runCatching { unregisterReceiver(unlockReceiver) }
        handler.removeCallbacksAndMessages(null)
        DebugLog.log(this, "A11y", "destroyed")
        super.onDestroy()
    }
}
