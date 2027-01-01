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
 * App-agnostic triggers (no per-app adapters); the heuristics live in [CopySignal] and are unit tested:
 *
 *  1. click      — a click whose label says 复制 / Copy.
 *  2. toast      — a Toast or announcement that reports a finished copy (also covers in-app banners).
 *  3. menu-closed— a popup window advertising a 复制 item is watched until it disappears. Apps like QQ
 *                   emit no click event when their menu item is tapped, so the menu going away is the
 *                   only available signal.
 *  4. armed      — after a text selection, any click / window change within a few seconds counts.
 *  5. catch-up   — on unlock the clipboard is read once more, so a missed trigger becomes a delay.
 *
 * Every trigger ends the same way: briefly launch our invisible WidgetPushActivity, which is a
 * legitimate foreground window and therefore allowed to call ClipboardManager.getPrimaryClip().
 */
class ClipboardAccessibilityService : AccessibilityService() {

    companion object {
        /** How long we keep watching a copy menu for it to close. */
        private const val MENU_WATCH_MAX_MS = 12_000L
        private const val MENU_POLL_MS = 250L
        /** Time the popup gets to show up in the window list before a miss may count as "closed". */
        private const val MENU_GRACE_MS = 1_500L

        /** How long after a text selection we still treat a click as "the user probably just copied". */
        private const val SELECTION_ARM_MS = 6_000L
        /** Minimum gap between two live triggers. */
        private const val TRIGGER_THROTTLE_MS = 700L
        /** Minimum gap between two catch-up reads. */
        private const val CATCHUP_THROTTLE_MS = 5_000L
        /**
         * After one of our own reads has taken focus, the system selection toolbar (and custom
         * popups) disappear and reappear. Those window events must not chain into another read,
         * or the toolbar flickers while the user is still selecting text.
         */
        private const val SELF_READ_COOLDOWN_MS = 2_000L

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
    /** Events arriving before this instant are fallout from our own read; they are ignored. */
    private var ignoreEventsUntil = 0L
    /** Deadline until which a click/popup is assumed to be the copy action that follows a selection. */
    private var selectionArmedUntil = 0L
    private var lastPkg = ""

    private val readRunnable = Runnable { launchSilentRead() }

    private var menuWatchDeadline = 0L
    private var menuWatchPkg = ""
    /** Set once the copy menu has actually been observed in a window, so a miss is not a close. */
    private var menuWatchSeen = false
    private var menuWatchStartMs = 0L
    /** Window id carried by the event that announced the copy menu; -1 when unknown. */
    private var menuWatchWindowId = -1

    /**
     * Watches a copy menu until it closes, then reads the clipboard. Some apps (QQ) expose the menu
     * window and its labels but emit nothing at all when the item is tapped, so the disappearance of
     * the menu is the only available "copy happened" signal. Polling the node tree does not steal
     * focus, unlike the read itself.
     *
     * The menu must be seen at least once before a miss counts as "closed", and the watch waits a
     * short grace period first. Otherwise the first poll (taken before the popup window is
     * discoverable) misreads as "already gone", launches our activity, and the resulting focus steal
     * is what makes the menu vanish — the very thing we would then blame on the user's tap.
     */
    private val menuWatchRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val elapsed = now - menuWatchStartMs
            val visible = isCopyMenuVisible()
            if (visible) menuWatchSeen = true

            when (CopySignal.judgeMenuWatch(
                menuVisible = visible,
                menuSeenBefore = menuWatchSeen,
                elapsedMs = elapsed,
                graceMs = MENU_GRACE_MS,
                maxMs = MENU_WATCH_MAX_MS
            )) {
                CopySignal.MenuWatchVerdict.KEEP_POLLING -> handler.postDelayed(this, MENU_POLL_MS)
                CopySignal.MenuWatchVerdict.TIMEOUT ->
                    DebugLog.log(this@ClipboardAccessibilityService, "A11y", "menu watch timeout")
                CopySignal.MenuWatchVerdict.NEVER_SEEN -> {
                    // Never saw the menu; don't guess — a read here would steal focus for nothing.
                    DebugLog.log(this@ClipboardAccessibilityService, "A11y", "menu never visible, skip")
                    dumpMenuDebug("never")
                    stopMenuWatch()
                }
                CopySignal.MenuWatchVerdict.CLOSED -> {
                    DebugLog.log(this@ClipboardAccessibilityService, "A11y", "menu closed after ${elapsed}ms")
                    trigger(CopySignal.REASON_MENU_CLOSED, menuWatchPkg, 120L)
                }
            }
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

        // A read we just performed makes selection toolbars / popups vanish and reappear. Ignore the
        // churn so it cannot trigger another read (that feedback loop made the toolbar flicker).
        if (now < ignoreEventsUntil) return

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
            if (CopySignal.isMeaningfulSelection(event.fromIndex, event.toIndex)) {
                selectionArmedUntil = now + SELECTION_ARM_MS
            }
            return
        }

        val joined = collectEventText(event).lowercase()

        val reason: String = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                when {
                    CopySignal.hasCopyClickLabel(joined) -> CopySignal.REASON_CLICK
                    now < selectionArmedUntil -> CopySignal.REASON_ARMED_CLICK
                    else -> null
                }
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> {
                if (CopySignal.looksLikeCopyToast(joined)) CopySignal.REASON_TOAST else null
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                when {
                    // Unambiguous completion phrases only, so merely opening a menu never triggers.
                    CopySignal.hasStrongCopyPhrase(joined) -> CopySignal.REASON_BANNER
                    // A window whose text advertises 复制 is the copy menu itself (QQ-style). We cannot
                    // read yet — the clipboard still holds the old value — and QQ emits no event when
                    // its menu item is tapped. So watch the menu instead: read the moment it closes.
                    CopySignal.hasCopyMenuLabel(joined) -> {
                        startMenuWatch(pkg, event.windowId)
                        null
                    }
                    else -> null
                }
            }
            else -> null
        } ?: return

        trigger(reason, pkg, 180L)
    }

    /** Fires the silent read after [delayMs], throttled so one copy never reads twice. */
    private fun trigger(reason: String, pkg: String, delayMs: Long) {
        val now = System.currentTimeMillis()
        // While a copy menu is being watched, only its disappearance may fire — an "armed" click
        // here is usually just the tap that opened the menu, and reading then would dismiss it.
        if (!CopySignal.triggerAllowed(reason, watchingMenu = now < menuWatchDeadline)) return
        if (now - lastTriggerMs < TRIGGER_THROTTLE_MS) return
        lastTriggerMs = now
        selectionArmedUntil = 0L
        stopMenuWatch()

        ignoreEventsUntil = now + SELF_READ_COOLDOWN_MS
        DebugLog.log(this, "A11y", "trigger=$reason pkg=$pkg")
        handler.removeCallbacks(readRunnable)
        handler.postDelayed(readRunnable, delayMs)
    }

    private fun startMenuWatch(pkg: String, windowId: Int) {
        val now = System.currentTimeMillis()
        if (now < menuWatchDeadline) return // already watching this menu
        menuWatchWindowId = windowId
        menuWatchDeadline = now + MENU_WATCH_MAX_MS
        menuWatchPkg = pkg
        menuWatchSeen = false
        menuWatchStartMs = now
        DebugLog.log(this, "A11y", "menu watch start pkg=$pkg win=$menuWatchWindowId")
        dumpMenuDebug("start")
        handler.removeCallbacks(menuWatchRunnable)
        handler.postDelayed(menuWatchRunnable, MENU_POLL_MS)
    }

    private fun stopMenuWatch() {
        menuWatchDeadline = 0L
        menuWatchSeen = false
        menuWatchWindowId = -1
        handler.removeCallbacks(menuWatchRunnable)
    }

    /**
     * Looks for the copy menu across EVERY window, not just [rootInActiveWindow]. A popup menu
     * lives in its own window, and the active one is often still the page underneath — checking
     * only the active window made the very first poll report "menu gone" and fire the read, whose
     * focus steal is what actually dismissed the menu.
     */
    private fun isCopyMenuVisible(): Boolean {
        val all = runCatching { windows }.getOrNull().orEmpty()
        if (menuWatchWindowId > 0 && all.isNotEmpty() && all.any { it.id == menuWatchWindowId }) return true
        for (w in all) {
            val hit = runCatching {
                val root = w.root ?: return@runCatching false
                try {
                    subtreeHasCopyLabel(root, 0)
                } finally {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            }.getOrDefault(false)
            if (hit) return true
        }
        if (all.isNotEmpty()) return false
        // getWindows() unavailable — fall back to the active window.
        return runCatching {
            val root = rootInActiveWindow ?: return false
            try {
                subtreeHasCopyLabel(root, 0)
            } finally {
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }.getOrDefault(false)
    }

    /** Raw-log only: what the accessibility service can actually see while a menu is open. */
    private fun dumpMenuDebug(tag: String) {
        val prefs = getSharedPreferences("phonesync", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("a11y_raw_log", false)) return
        val all = runCatching { windows }.getOrNull().orEmpty()
        val sb = StringBuilder("$tag wins=${all.size} watchWin=$menuWatchWindowId")
        for (w in all) {
            val root = runCatching { w.root }.getOrNull()
            sb.append(" | id=").append(w.id).append(" type=").append(w.type)
                .append(" root=").append(if (root == null) "null" else "ok")
            if (root != null) {
                val texts = ArrayList<String>()
                collectNodeTexts(root, 0, texts)
                sb.append(" txt=").append(texts.joinToString(","))
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }
        DebugLog.log(this, "A11y", sb.toString())
    }

    private fun collectNodeTexts(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int, out: MutableList<String>) {
        if (depth > 4 || out.size >= 14) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        val count = node.childCount.coerceAtMost(12)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            try {
                collectNodeTexts(child, depth + 1, out)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
    }

    private fun subtreeHasCopyLabel(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 6) return false
        if (CopySignal.isCopyMenuNodeLabel(node.text?.toString())) return true
        if (CopySignal.isCopyMenuNodeLabel(node.contentDescription?.toString())) return true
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
        ignoreEventsUntil = now + SELF_READ_COOLDOWN_MS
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
        runCatching { unregisterReceiver(unlockReceiver) }
        handler.removeCallbacksAndMessages(null)
        DebugLog.log(this, "A11y", "destroyed")
        super.onDestroy()
    }
}
