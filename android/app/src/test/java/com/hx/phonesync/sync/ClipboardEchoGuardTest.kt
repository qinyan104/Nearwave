package com.hx.phonesync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardEchoGuardTest {

    /**
     * The Go daemon computes the same echo-suppression hash in `pc/internal/clipboard.ContentHash`
     * (mime + 0x00 + data, SHA-256, lowercase hex). Both ends exchange this value in the clipboard
     * message and look it up in their own guard — if the two implementations ever stop agreeing
     * byte-for-byte, echo suppression stops working silently and PC<->phone ping-pong forever.
     *
     * The identical vector is pinned in `pc/internal/clipboard/loopguard_test.go`.
     */
    @Test
    fun `hash matches the cross-language golden vector used by the Go daemon`() {
        val expected = "97ef98f924d843749ab0e7f56c8362af9c86e7d214492543f8dbfb6cdf679037" // sha256("text/plain" + 0x00 + "hello")
        assertEquals(expected, ClipboardEchoGuard().hash("text/plain", "hello".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun `hash for non-ascii text matches the golden vector`() {
        // UTF-8 bytes must be hashed as-is; a UTF-16 or charset-mismatched encoding would differ.
        val expected = "670d9743542cae3ea7ebe36af56bd53648b0a1126162e78d81a32934a711302e" // sha256("你好")
        assertEquals(expected, Hashing.sha256Hex("你好"))
    }

    @Test
    fun `suppresses the same hash inside the window`() {
        val guard = ClipboardEchoGuard(windowMs = 3000L)
        guard.markIncoming("abc", nowMs = 1000L)
        assertTrue(guard.shouldSuppress("abc", nowMs = 1500L))
        assertTrue(guard.shouldSuppress("abc", nowMs = 3999L))
    }

    @Test
    fun `stops suppressing at the exact expiry instant`() {
        val guard = ClipboardEchoGuard(windowMs = 3000L)
        guard.markIncoming("abc", nowMs = 1000L)
        assertFalse(guard.shouldSuppress("abc", nowMs = 4000L))
    }

    @Test
    fun `other hashes are not suppressed`() {
        val guard = ClipboardEchoGuard(windowMs = 3000L)
        guard.markIncoming("abc", nowMs = 1000L)
        assertFalse(guard.shouldSuppress("def", nowMs = 1500L))
    }

    @Test
    fun `same text with a different mime is a different echo`() {
        val guard = ClipboardEchoGuard(windowMs = 3000L)
        val text = guard.hash("text/plain", "hello".toByteArray(Charsets.UTF_8))
        val html = guard.hash("text/html", "hello".toByteArray(Charsets.UTF_8))
        assertTrue(text != html)
        guard.markIncoming(text, nowMs = 1000L)
        assertFalse(guard.shouldSuppress(html, nowMs = 1500L))
    }
}
