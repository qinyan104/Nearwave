package com.hx.phonesync.sync

/**
 * Decides whether a clipboard read may be pushed to the PC.
 *
 * Silent reads fire on unlock and on app-open, so the same clipboard text would otherwise be pushed
 * again every time. Manual entry points (tile / widget / share) must always go through.
 */
class SilentReadDedup(private val lastHash: String?) {

    /**
     * @param text the clipboard text read just now (empty means "nothing to push")
     * @param silent true for the automatic reads, false for a user-initiated push
     * @return true when it should be pushed
     */
    fun shouldPush(text: String, silent: Boolean): Boolean {
        if (text.isEmpty()) return false
        if (!silent) return true
        return Hashing.sha256Hex(text) != lastHash
    }
}
