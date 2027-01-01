package com.hx.phonesync.sync

import java.security.MessageDigest

/** Small shared helpers so the same digest is not re-implemented in several files. */
object Hashing {
    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
