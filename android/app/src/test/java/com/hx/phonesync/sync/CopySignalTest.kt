package com.hx.phonesync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CopySignalTest {

    // ---- Toast wording, taken from real resources.arsc scans of popular Chinese apps ----

    private val realCopyToasts = listOf(
        "已复制",                                  // 微信 / 小红书 / 哔哩哔哩
        "内容已复制",                               // 微信 / 企业微信 / 抖音
        "已复制到剪切板",                            // 微信 / 高德
        "已复制到剪贴板",                            // 微信 / 小米便签
        "已添加到剪贴板",                            // MIUI 短信 / 便签
        "你已成功复制到粘贴板",                       // QQ
        "号码已复制到剪贴板",                          // 企业微信
        "你的视频专属口令已复制到剪切板",               // 抖音
        "地址已复制至粘贴板",                          // 小红书
        "淘口令已复制",                              // 淘宝
        "京口令已复制",                              // 京东
        "多多口令已复制",                            // 拼多多
        "复制成功",                                 // QQ / 钉钉
        "复制链接成功",                              // QQ
        "已经复制到剪贴板",                           // 美团
        "口令已复制到剪切板",                          // 夸克
        "Copied to clipboard",                     // 英文 App
        "copied"
    )

    @Test
    fun `real copy toasts are recognised`() {
        for (text in realCopyToasts) {
            assertTrue("should be a copy toast: $text", CopySignal.looksLikeCopyToast(text.lowercase()))
        }
    }

    private val nonCopyToasts = listOf(
        "复制失败",
        "复制链接失败",
        "无法复制",
        "不能复制或下载",
        "剪切板无内容",
        "剪贴板不可用",
        "请开启剪贴板权限",
        "允许读取剪贴板",
        "是否复制",
        "复制内容为空",
        "该网页读取了你的剪切板内容",
        "网络异常",
        "已保存"
    )

    @Test
    fun `failure and permission messages are rejected`() {
        for (text in nonCopyToasts) {
            assertFalse("should NOT be a copy toast: $text", CopySignal.looksLikeCopyToast(text.lowercase()))
        }
    }

    @Test
    fun `empty toast is rejected`() {
        assertFalse(CopySignal.looksLikeCopyToast(""))
    }

    // ---- Click labels ----

    @Test
    fun `click labels`() {
        assertTrue(CopySignal.hasCopyClickLabel("复制"))
        assertTrue(CopySignal.hasCopyClickLabel("copy"))
        assertTrue(CopySignal.hasCopyClickLabel("拷贝"))
        assertFalse(CopySignal.hasCopyClickLabel("转发"))
        assertFalse(CopySignal.hasCopyClickLabel("删除"))
    }

    // ---- Menu labels ----

    @Test
    fun `qq copy menu window text is recognised`() {
        // exact text captured on device: TYPE_WINDOW_STATE_CHANGED, QQ copy menu
        val qqMenu = "复制|转发|部分选中|删除|多选|引用|收藏|翻译|提醒|截图"
        assertTrue(CopySignal.hasCopyMenuLabel(qqMenu))
    }

    @Test
    fun `sentence mentioning the word copy is not a menu`() {
        assertFalse(CopySignal.hasCopyMenuLabel("可以复制这段文字"))
        assertFalse(CopySignal.hasCopyMenuLabel("消息|复制这段文字"))
        assertFalse(CopySignal.hasCopyMenuLabel(""))
    }

    @Test
    fun `node label must match whole label`() {
        assertTrue(CopySignal.isCopyMenuNodeLabel("复制"))
        assertTrue(CopySignal.isCopyMenuNodeLabel(" Copy "))
        assertFalse(CopySignal.isCopyMenuNodeLabel("复制链接"))
        assertFalse(CopySignal.isCopyMenuNodeLabel(null))
        assertFalse(CopySignal.isCopyMenuNodeLabel(""))
    }

    // ---- Selection ----

    @Test
    fun `selection needs a non empty range`() {
        assertTrue(CopySignal.isMeaningfulSelection(2, 5))
        assertFalse(CopySignal.isMeaningfulSelection(2, 2))
        assertFalse(CopySignal.isMeaningfulSelection(-1, -1))
        assertFalse(CopySignal.isMeaningfulSelection(5, 2))
    }

    // ---- Menu watch state machine (regression for the menu-closing-too-fast bug) ----

    private fun judge(visible: Boolean, seen: Boolean, elapsed: Long) =
        CopySignal.judgeMenuWatch(visible, seen, elapsed, graceMs = 1500, maxMs = 12_000)

    @Test
    fun `first poll miss within grace keeps polling instead of closing`() {
        // The popup is not yet in the window list on the very first poll.
        assertEquals(
            CopySignal.MenuWatchVerdict.KEEP_POLLING,
            judge(visible = false, seen = false, elapsed = 250)
        )
    }

    @Test
    fun `menu that never shows up is never treated as closed`() {
        assertEquals(
            CopySignal.MenuWatchVerdict.NEVER_SEEN,
            judge(visible = false, seen = false, elapsed = 2000)
        )
    }

    @Test
    fun `menu visible then gone counts as closed`() {
        assertEquals(
            CopySignal.MenuWatchVerdict.KEEP_POLLING,
            judge(visible = true, seen = true, elapsed = 400)
        )
        assertEquals(
            CopySignal.MenuWatchVerdict.CLOSED,
            judge(visible = false, seen = true, elapsed = 3000)
        )
    }

    @Test
    fun `watch times out`() {
        assertEquals(
            CopySignal.MenuWatchVerdict.TIMEOUT,
            judge(visible = true, seen = true, elapsed = 12_001)
        )
    }

    // ---- Trigger precedence ----

    @Test
    fun `armed triggers cannot pre-empt a menu watch`() {
        assertFalse(CopySignal.triggerAllowed(CopySignal.REASON_ARMED_CLICK, watchingMenu = true))
        assertFalse(CopySignal.triggerAllowed(CopySignal.REASON_ARMED_WINDOW, watchingMenu = true))
        assertTrue(CopySignal.triggerAllowed(CopySignal.REASON_MENU_CLOSED, watchingMenu = true))
        assertTrue(CopySignal.triggerAllowed(CopySignal.REASON_ARMED_CLICK, watchingMenu = false))
        assertTrue(CopySignal.triggerAllowed(CopySignal.REASON_TOAST, watchingMenu = false))
    }
}
