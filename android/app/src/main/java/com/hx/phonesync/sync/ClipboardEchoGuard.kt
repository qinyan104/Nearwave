package com.hx.phonesync.sync

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Prevents clipboard echo loops across PC <-> Android sync.
 */
class ClipboardEchoGuard(
    private val windowMs: Long = 3000L
) {
    private val suppressed = ConcurrentHashMap<String, Long>()

    fun hash(mime: String, data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(mime.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(data)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun markIncoming(sha256: String, nowMs: Long = System.currentTimeMillis()) {
        prune(nowMs)
        suppressed[sha256] = nowMs + windowMs
    }

    fun shouldSuppress(sha256: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        prune(nowMs)
        val expireAt = suppressed[sha256] ?: return false
        return nowMs < expireAt
    }

    private fun prune(nowMs: Long) {
        suppressed.entries.removeIf { nowMs >= it.value }
    }
}
