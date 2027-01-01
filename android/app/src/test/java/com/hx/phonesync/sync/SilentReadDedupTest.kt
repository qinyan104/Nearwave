package com.hx.phonesync.sync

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
    fun `a whitespace difference counts as new text`() {
        val hash = Hashing.sha256Hex("hello")
        assertTrue(SilentReadDedup(lastHash = hash).shouldPush("hello ", silent = true))
    }

    @Test
    fun `manual push always goes through even when unchanged`() {
        val hash = Hashing.sha256Hex("hello")
        assertTrue(SilentReadDedup(lastHash = hash).shouldPush("hello", silent = false))
    }

    @Test
    fun `empty clipboard is never pushed`() {
        assertFalse(SilentReadDedup(lastHash = "").shouldPush("", silent = false))
        assertFalse(SilentReadDedup(lastHash = "").shouldPush("", silent = true))
    }
}
