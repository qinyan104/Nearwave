package com.hx.phonesync.sync

/**
 * Pure, Android-free judgement of "did the user just copy something?" signals.
 *
 * Extracted out of [ClipboardAccessibilityService] so the heuristics can be unit tested on the
 * JVM — the service itself needs an Android runtime and cannot be tested without instrumentation.
 */
object CopySignal {

    /** Labels on a clickable item that mean "copy". */
    val CLICK_KEYWORDS = listOf("复制", "拷贝", "剪切", "copy", "cut")

    /**
     * Words that show up in a *finished* copy Toast. Vendors keep renaming these
     * (已复制 / 复制成功 / 已添加到剪贴板 / 你已成功复制到粘贴板 / copied), so the list is only a
     * fast path — [looksLikeCopyToast] also accepts any message mentioning 复制 / 拷贝 / copied.
     */
    val TOAST_KEYWORDS = listOf(
        "已复制", "复制成功", "已拷贝", "复制完成", "拷贝成功",
        "剪贴板", "剪切板", "粘贴板",
        "copied"
    )

    /**
     * Words that mean the message is NOT a successful copy (failed, permission prompt, empty…).
     * A Toast that mentions 复制 but also one of these is ignored.
     */
    val NEGATIVE_KEYWORDS = listOf(
        "失败", "无法", "不能", "不可", "不支持", "禁止", "是否", "确认",
        "权限", "允许", "请", "想要", "已经复制过", "无内容", "为空",
        // "该网页读取了你的剪切板内容" — a browser warning, not a copy confirmation
        "读取"
    )

    /** Whole labels of a copy menu item, used both on window-changed events and in the node tree. */
    val MENU_LABELS = setOf("复制", "拷贝", "copy", "copy text", "复制文本")

    /** Separators Android joins event labels with. */
    private val LABEL_SEPARATORS = charArrayOf('|', ' ', ',', '，', '\n', '\t')

    /** Trigger reasons, used for logging and for the "armed triggers must not pre-empt a menu watch" rule. */
    const val REASON_CLICK = "click"
    const val REASON_ARMED_CLICK = "armed-click"
    const val REASON_ARMED_WINDOW = "armed-window"
    const val REASON_TOAST = "toast"
    const val REASON_BANNER = "banner"
    const val REASON_MENU_CLOSED = "menu-closed"

    /** True when a selection-change event actually describes a non-empty selection. */
    fun isMeaningfulSelection(fromIndex: Int, toIndex: Int): Boolean =
        fromIndex >= 0 && toIndex > fromIndex

    /** True when the text on a clicked item names a copy action. */
    fun hasCopyClickLabel(text: String): Boolean {
        val lower = text.lowercase()
        return CLICK_KEYWORDS.any { lower.contains(it) }
    }

    /**
     * True when a Toast / announcement reports a finished copy.
     *
     * Accepts any message that mentions 复制 / 拷贝 / copied or a clipboard word (剪贴板 / 剪切板 /
     * 粘贴板), and rejects the ones that are failures, empty-clipboard notices or permission prompts.
     */
    fun looksLikeCopyToast(text: String): Boolean {
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        if (NEGATIVE_KEYWORDS.any { lower.contains(it) }) return false
        if (TOAST_KEYWORDS.any { lower.contains(it) }) return true
        return lower.contains("复制") || lower.contains("拷贝") || lower.contains("copied")
    }

    /**
     * True when a window-changed event advertises a copy menu item. Event text joins the window's
     * labels, so we split it and require a whole label to match — a page merely containing the word
     * 复制 inside a sentence must not arm the watcher.
     */
    fun hasCopyMenuLabel(joined: String): Boolean =
        joined.lowercase().split(*LABEL_SEPARATORS)
            .any { it.trim() in MENU_LABELS }

    /** True when a given node label is exactly one of the copy menu items. */
    fun isCopyMenuNodeLabel(label: String?): Boolean =
        !label.isNullOrBlank() && label.trim().lowercase() in MENU_LABELS

    /**
     * Outcome of one poll of the copy-menu watcher.
     *
     * The [NEVER_SEEN] case is the important one: an app's popup window is not always in the window
     * list on the very first poll, so a miss before [MENU_GRACE_MS] must not be read as "the menu
     * closed" — firing the read then steals focus and is what actually closes the menu.
     */
    enum class MenuWatchVerdict { KEEP_POLLING, CLOSED, NEVER_SEEN, TIMEOUT }

    fun judgeMenuWatch(
        menuVisible: Boolean,
        menuSeenBefore: Boolean,
        elapsedMs: Long,
        graceMs: Long,
        maxMs: Long
    ): MenuWatchVerdict = when {
        elapsedMs > maxMs -> MenuWatchVerdict.TIMEOUT
        menuVisible -> MenuWatchVerdict.KEEP_POLLING
        !menuSeenBefore && elapsedMs < graceMs -> MenuWatchVerdict.KEEP_POLLING
        !menuSeenBefore -> MenuWatchVerdict.NEVER_SEEN
        else -> MenuWatchVerdict.CLOSED
    }

    /**
     * While a copy menu is being watched, only its disappearance may fire: an "armed" click in that
     * window is usually just the tap that opened the menu, and reading then would dismiss it.
     */
    fun triggerAllowed(reason: String, watchingMenu: Boolean): Boolean =
        !(watchingMenu && (reason == REASON_ARMED_CLICK || reason == REASON_ARMED_WINDOW))
}
