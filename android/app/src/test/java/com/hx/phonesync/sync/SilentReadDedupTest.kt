package com.hx.phonesync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentReadDedupTest {

    @Test
    fun `first silent read is pushed`() {
        assertTrue(SilentReadDedup(lastHash = "").shouldPush("hello", silent = true))
    }

    @Test
    fun `repeated silent read of the same text is skipped`() {
        val hash = Hashing.sha256Hex("hello")
        assertFalse(SilentReadDedup(lastHash = hash).shouldPush("hello", silent = true))
    }

    @Test
    fun `silent read of new text is pushed`() {
        val hash = Hashing.sha256Hex("hello")
        assertTrue(SilentReadDedup(lastHash = hash).shouldPush("hello world", silent = true))
    }

    @Test
    fun `manual push always goes through even if unchanged`() {
        val hash = Hashing.sha256Hex("hello")
        assertTrue(SilentReadDedup(lastHash = hash).shouldPush("hello", silent = false))
    }

    @Test
    fun `empty text is never pushed`() {
        assertFalse(SilentReadDedup(lastHash = null).shouldPush("", silent = false))
        assertFalse(SilentReadDedup(lastHash = null).shouldPush("", silent = true))
    }

    @Test
    fun `hash is stable and differs for different input`() {
        assertEquals(Hashing.sha256Hex("hello"), Hashing.sha256Hex("hello"))
        assertEquals(64, Hashing.sha256Hex("hello").length)
        assertTrue(Hashing.sha256Hex("hello") != Hashing.sha256Hex("hello "))
    }
}
