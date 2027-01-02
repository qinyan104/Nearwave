package com.hx.phonesync.sync

import org.json.JSONObject
import com.hx.phonesync.media.HotPhotoEvent
import java.util.UUID

/**
 * Shared JSON builders aligned with PROTOCOL.md.
 */
object ProtocolMessages {
    fun pairRequest(
        deviceId: String,
        deviceName: String,
        pairCode: String,
        certPem: String
    ): String {
        return JSONObject().apply {
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("platform", "android")
            put("pair_code", pairCode)
            put("cert_pem", certPem)
        }.toString()
    }

    fun clipboardEvent(
        sourceDeviceId: String,
        text: String,
        sha256: String
    ): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return JSONObject().apply {
            put("type", "clipboard")
            put("id", UUID.randomUUID().toString())
            put("source_device_id", sourceDeviceId)
            put("timestamp_ms", System.currentTimeMillis())
            put("payload", JSONObject().apply {
                put("mime", "text/plain")
                put("sha256", sha256)
                put("size_bytes", bytes.size.toLong())
                put("text", text)
            })
        }.toString()
    }

    fun clipboardBatchEvent(
        sourceDeviceId: String,
        items: List<QueuedClip>
    ): String {
        val arr = org.json.JSONArray()
        for (it in items) {
            arr.put(JSONObject().apply {
                put("mime", "text/plain")
                put("sha256", it.sha256)
                put("size_bytes", it.sizeBytes)
                put("text", it.text)
            })
        }
        return JSONObject().apply {
            put("type", "clipboard_batch")
            put("id", UUID.randomUUID().toString())
            put("source_device_id", sourceDeviceId)
            put("timestamp_ms", System.currentTimeMillis())
            put("items", arr)
        }.toString()
    }

    fun photoNewEvent(
        sourceDeviceId: String,
        event: HotPhotoEvent
    ): String {
        return JSONObject().apply {
            put("type", "photo_new")
            put("id", UUID.randomUUID().toString())
            put("source_device_id", sourceDeviceId)
            put("timestamp_ms", System.currentTimeMillis())
            put("photo", JSONObject().apply {
                put("media_id", event.mediaId)
                put("file_name", event.fileName)
                put("rel_path", event.relPath)
                put("size_bytes", event.sizeBytes)
                put("taken_at_ms", event.takenAtMs)
            })
        }.toString()
    }

    fun pingEvent(sourceDeviceId: String): String {
        return JSONObject().apply {
            put("type", "ping")
            put("id", UUID.randomUUID().toString())
            put("source_device_id", sourceDeviceId)
            put("timestamp_ms", System.currentTimeMillis())
        }.toString()
    }

    fun pongEvent(sourceDeviceId: String, pingId: String): String {
        return JSONObject().apply {
            put("type", "pong")
            put("id", pingId)
            put("source_device_id", sourceDeviceId)
            put("timestamp_ms", System.currentTimeMillis())
        }.toString()
    }

    fun disconnectEvent(sourceDeviceId: String, reason: String = "manual"): String {
        return JSONObject().apply {
            put("type", "disconnect")
            put("id", UUID.randomUUID().toString())
            put("source_device_id", sourceDeviceId)
            put("timestamp_ms", System.currentTimeMillis())
            put("reason", reason)
        }.toString()
    }
}
