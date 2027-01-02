package com.hx.phonesync.sync

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for the Android client's connection lifecycle.
 * Every UI surface (Home, Files, Clipboard, ConnLog, Notification, Widget, QS Tile)
 * reads from [ConnectionStateStore.state] instead of maintaining separate flags or
 * guessing state from status strings.
 */
enum class ConnectionPhase {
    UNPAIRED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    RETRY_PAUSED,
    DISCONNECTED_MANUAL,
    DISCONNECTED_BY_PEER,
    REVOKED
}

data class ConnectionSnapshot(
    val phase: ConnectionPhase = ConnectionPhase.UNPAIRED,
    val pcIp: String = "",
    val retryAttempt: Int = 0,
    val maxRetries: Int = 6,
    val nextRetryDelaySec: Int = 0,
    val reason: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val isPaired: Boolean
        get() = pcIp.isNotEmpty() && phase != ConnectionPhase.UNPAIRED

    val isOnline: Boolean
        get() = phase == ConnectionPhase.CONNECTED

    val isManualPaused: Boolean
        get() = phase == ConnectionPhase.DISCONNECTED_MANUAL ||
            phase == ConnectionPhase.DISCONNECTED_BY_PEER

    val isConnectingOrReconnecting: Boolean
        get() = phase == ConnectionPhase.CONNECTING ||
            phase == ConnectionPhase.RECONNECTING

    fun notificationText(): String = when (phase) {
        ConnectionPhase.UNPAIRED -> "未配对，请先扫码配对电脑"
        ConnectionPhase.CONNECTING -> "正在连接电脑: $pcIp ..."
        ConnectionPhase.CONNECTED -> "已连接 (mTLS 1.3): $pcIp"
        ConnectionPhase.RECONNECTING -> {
            val suffix = if (nextRetryDelaySec > 0) "，${nextRetryDelaySec}s 后重试 ($retryAttempt/$maxRetries)" else " ($retryAttempt/$maxRetries)"
            "连接中断$suffix"
        }
        ConnectionPhase.RETRY_PAUSED -> "未连接（已暂停自动重连，点此或切网恢复）"
        ConnectionPhase.DISCONNECTED_MANUAL -> "已手动断开（保留配对）"
        ConnectionPhase.DISCONNECTED_BY_PEER -> "电脑端已断开（保留配对）"
        ConnectionPhase.REVOKED -> "连接被拒（可能已被电脑吊销，请重新配对）"
    }

    fun widgetTitle(): String = when (phase) {
        ConnectionPhase.CONNECTED -> "PhoneSync · 已连接"
        ConnectionPhase.CONNECTING, ConnectionPhase.RECONNECTING -> "PhoneSync · 连接中..."
        ConnectionPhase.DISCONNECTED_MANUAL, ConnectionPhase.DISCONNECTED_BY_PEER -> "PhoneSync · 已断开"
        ConnectionPhase.REVOKED -> "PhoneSync · 已吊销"
        ConnectionPhase.UNPAIRED -> "PhoneSync · 未配对"
        ConnectionPhase.RETRY_PAUSED -> "PhoneSync · 未连接"
    }

    fun homeSubtitle(): String = when (phase) {
        ConnectionPhase.CONNECTED -> "在线 · $pcIp · mTLS 1.3"
        ConnectionPhase.CONNECTING -> "正在连接 · $pcIp"
        ConnectionPhase.RECONNECTING -> {
            val base = "重连中 ($retryAttempt/$maxRetries)"
            val delayPart = if (nextRetryDelaySec > 0) " · ${nextRetryDelaySec}s 后重试" else ""
            "$base$delayPart"
        }
        ConnectionPhase.RETRY_PAUSED -> "未连接（已暂停重连）· $pcIp"
        ConnectionPhase.DISCONNECTED_MANUAL -> "已手动断开 · $pcIp"
        ConnectionPhase.DISCONNECTED_BY_PEER -> "电脑端已断开 · $pcIp"
        ConnectionPhase.REVOKED -> "已被电脑端吊销，请重新扫码配对"
        ConnectionPhase.UNPAIRED -> "扫码即可与 Windows 11 建立双向信任"
    }
}

object ConnectionStateStore {
    const val PREF_MANUAL_DISCONNECT = "manual_disconnect"
    const val PREF_DISCONNECT_BY = "disconnect_by"
    const val DISCONNECT_BY_LOCAL = "local"
    const val DISCONNECT_BY_PEER = "peer"

    private val _state = MutableStateFlow(ConnectionSnapshot())
    val state: StateFlow<ConnectionSnapshot> = _state.asStateFlow()

    private val _clipboardRevision = MutableStateFlow(0L)
    val clipboardRevision: StateFlow<Long> = _clipboardRevision.asStateFlow()

    val current: ConnectionSnapshot
        get() = _state.value

    fun update(snapshot: ConnectionSnapshot) {
        _state.value = snapshot.copy(updatedAtMs = System.currentTimeMillis())
    }

    fun bumpClipboardRevision() {
        _clipboardRevision.value = _clipboardRevision.value + 1L
    }

    fun restoreFromPrefs(context: Context): ConnectionSnapshot {
        val prefs = context.getSharedPreferences("phonesync", Context.MODE_PRIVATE)
        val ip = prefs.getString("pc_ip", "").orEmpty().trim()
        val manual = prefs.getBoolean(PREF_MANUAL_DISCONNECT, false)
        val by = prefs.getString(PREF_DISCONNECT_BY, "").orEmpty()
        val snap = when {
            ip.isEmpty() -> ConnectionSnapshot(phase = ConnectionPhase.UNPAIRED, pcIp = "")
            manual && by == DISCONNECT_BY_PEER -> ConnectionSnapshot(phase = ConnectionPhase.DISCONNECTED_BY_PEER, pcIp = ip)
            manual -> ConnectionSnapshot(phase = ConnectionPhase.DISCONNECTED_MANUAL, pcIp = ip)
            else -> ConnectionSnapshot(phase = ConnectionPhase.RETRY_PAUSED, pcIp = ip)
        }
        update(snap)
        return snap
    }
}
