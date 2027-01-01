package com.hx.phonesync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardEchoGuardTest {

    @Test
    fun `suppresses the same hash inside the window`() {
        val guard = ClipboardEchoGuard(windowMs = 3000L)
        guard.markIncoming("abc", nowMs = 1000L)
        assertTrue(guard.shouldSuppress("abc", nowMs = 1500L))
    }

    @Test
    fun `stops suppressing after the window expires`() {
        val guard = ClipboardEchoGuard(windowMs = 3000L)
        guard.markIncoming("abc", nowMs = 1000L)
        assertFalse(guard.shouldSuppress("abc", nowMs = 4001L))
    }

    @Test
    fun `other hashes are not suppressed`() {
        val guard = ClipboardEchoGuard(windowMs = 3000L)
        guard.markIncoming("abc", nowMs = 1000L)
        assertFalse(guard.shouldSuppress("def", nowMs = 1500L))
    }

    @Test
    fun `hash depends on mime and data`() {
        val guard = ClipboardEchoGuard()
        val a = guard.hash("text/plain", byteArrayOf(1, 2, 3))
        val b = guard.hash("text/plain", byteArrayOf(1, 2, 3))
        val c = guard.hash("image/png", byteArrayOf(1, 2, 3))
        val d = guard.hash("text/plain", byteArrayOf(1, 2, 4))
        assertTrue(a == b)
        assertTrue(a != c)
        assertTrue(a != d)
    }
}
