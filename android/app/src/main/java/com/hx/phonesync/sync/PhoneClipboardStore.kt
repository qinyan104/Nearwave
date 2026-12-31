package com.hx.phonesync.sync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class QueuedClip(
    val text: String,
    val sha256: String,
    val sizeBytes: Long
)

/**
 * Local deduplicated clipboard history buffer on Android (capped at 50 entries).
 * Used to batch-push accumulated items to PC with SHA-256 deduplication on both ends.
 */
class PhoneClipboardStore(context: Context) {
    private val prefs = context.getSharedPreferences("phonesync_clips", Context.MODE_PRIVATE)
    private val key = "items_json"
    private val maxItems = 50

    @Synchronized
    fun record(text: String, sha256: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) return
        val existing = loadAll().filterNot { it.sha256 == sha256 }.toMutableList()
        existing.add(0, QueuedClip(text = text, sha256 = sha256, sizeBytes = bytes.size.toLong()))
        val trimmed = existing.take(maxItems)
        saveAll(trimmed)
    }

    @Synchronized
    fun loadAll(): List<QueuedClip> {
        val raw = prefs.getString(key, "[]").orEmpty()
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        val out = ArrayList<QueuedClip>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("text")
            val h = o.optString("sha256")
            if (t.isEmpty() || h.isEmpty()) continue
            out.add(QueuedClip(t, h, o.optLong("size_bytes", t.toByteArray(Charsets.UTF_8).size.toLong())))
        }
        return out
    }

    private fun saveAll(items: List<QueuedClip>) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(JSONObject().apply {
                put("text", it.text)
                put("sha256", it.sha256)
                put("size_bytes", it.sizeBytes)
            })
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }
}
