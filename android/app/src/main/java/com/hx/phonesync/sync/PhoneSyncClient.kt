package com.hx.phonesync.sync

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hx.phonesync.media.HotPhotoEvent
import com.hx.phonesync.protocol.ProtocolConstants
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.security.LocalIdentity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handles one-time TLS pairing and persistent mTLS 1.3 WebSocket sync to the PC,
 * with automatic exponential-backoff reconnection.
 */
class PhoneSyncClient(
    private val identityManager: DeviceIdentityManager,
    private val localIdentity: LocalIdentity,
    private val echoGuard: ClipboardEchoGuard,
    private val onRemoteClipboard: (String) -> Unit,
    private val onStatusChange: (String) -> Unit,
    private val onConnectionChange: (Boolean) -> Unit = {},
    /** Connection lifecycle trace (DebugLog), so a silent drop can be dated afterwards. */
    private val onEvent: (String) -> Unit = {}
) {
    private var webSocket: WebSocket? = null
    private var client: OkHttpClient? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wantConnected = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    @Volatile
    private var targetIp: String = ""
    @Volatile
    private var backoffMs: Long = 2000L
    @Volatile
    private var failCount: Int = 0
    private val maxAutoRetries = 6
    private var reconnectRunnable: Runnable? = null
    /** Last time a socket was actually opened — guards against duplicate immediate attempts. */
    private var lastAttemptAt = 0L

    fun pair(
        pcIp: String,
        pairCode: String,
        deviceName: String = "Redmi-K60",
        expectedFpPrefix: String = ""
    ): Result<String> {
        return runCatching {
            val (ctx, tm) = identityManager.buildPairingSSLContext()
            val pairClient = OkHttpClient.Builder()
                .sslSocketFactory(ctx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()

            val bodyJson = ProtocolMessages.pairRequest(
                deviceId = localIdentity.deviceId,
                deviceName = deviceName,
                pairCode = pairCode.trim(),
                certPem = localIdentity.certPem
            )
            val req = Request.Builder()
                .url("https://$pcIp:48193/api/v1/pair")
                .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            pairClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Pairing failed (${resp.code}): $text")
                }
                val json = JSONObject(text)
                if (!json.optBoolean("ok")) {
                    throw IllegalStateException(json.optString("error", "pairing rejected"))
                }
                val pcCertPem = json.getString("cert_pem")
                val expected = expectedFpPrefix.trim().lowercase()
                if (expected.isNotEmpty()) {
                    val cert = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(pcCertPem.toByteArray(Charsets.UTF_8)))
                    val actualFp = MessageDigest.getInstance("SHA-256")
                        .digest(cert.encoded)
                        .joinToString("") { "%02x".format(it) }
                    if (!actualFp.startsWith(expected)) {
                        throw SecurityException("PC certificate fingerprint mismatch (possible MITM)")
                    }
                }
                identityManager.saveTrustedPcCert(pcCertPem)
                json.optString("device_name", "PC")
            }
        }
    }

    fun connect(pcIp: String, trigger: String = "auto") {
        if (pcIp.isBlank()) return
        val newIp = pcIp.trim()
        if (connected.get() && targetIp == newIp && webSocket != null) {
            return
        }
        // Repeated ACTION_START while a socket is already being opened must not stack attempts.
        if (targetIp == newIp && System.currentTimeMillis() - lastAttemptAt < 1500L) {
            onEvent("connect ignored (attempt in flight) ip=$newIp")
            return
        }
        targetIp = newIp
        wantConnected.set(true)
        failCount = 0
        backoffMs = 2000L
        onEvent("connect ip=$newIp trigger=$trigger")
        openSocket()
    }

    /** Called when the default network changes (Wi-Fi <-> cellular, hotspot). */
    fun reconnectNow() {
        if (!wantConnected.get() || targetIp.isBlank()) return
        if (connected.get() && webSocket != null) return
        // Network callbacks can flap (MIUI fires onAvailable on every switch). Attempting a
        // reconnect on each one is what looked like "疯狂重连"; take at most one per 5 s.
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < 5_000L) {
            onEvent("network reconnect ignored (recent attempt)")
            return
        }
        cancelReconnect()
        // Resume only if auto-retry had given up; otherwise keep the backoff progression.
        if (failCount > maxAutoRetries) {
            failCount = 0
            backoffMs = 2000L
        }
        onEvent("network reconnect")
        openSocket()
    }

    private fun openSocket() {
        val ip = targetIp
        val pcCert = identityManager.loadTrustedPcCert() ?: run {
            onStatusChange("未配对，请先输入配对码")
            return
        }
        cancelReconnect()
        lastAttemptAt = System.currentTimeMillis()
        onEvent("openSocket ip=$ip")
        val old = webSocket
        webSocket = null
        connected.set(false)
        onConnectionChange(false)
        runCatching { old?.cancel() }

        val ok = client ?: run {
            val (ctx, tm) = identityManager.buildPinnedSSLContext(localIdentity, pcCert)
            OkHttpClient.Builder()
                .sslSocketFactory(ctx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .pingInterval(15, TimeUnit.SECONDS)
                .connectTimeout(5, TimeUnit.SECONDS)
                .build().also { client = it }
        }

        val req = Request.Builder()
            .url("wss://$ip:${ProtocolConstants.CONTROL_PORT}/ws/v1/sync")
            .build()

        onStatusChange("正在连接 mTLS: $ip ...")
        var createdSocket: WebSocket? = null
        createdSocket = ok.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) return
                connected.set(true)
                failCount = 0
                backoffMs = 2000L
                onConnectionChange(true)
                Log.i("PhoneSync", "mTLS WS connected to $ip")
                onEvent("connected ip=$ip")
                onStatusChange("已连接 (mTLS 1.3): $ip")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                runCatching {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "clipboard_batch_ack" -> {
                            val ack = json.optJSONObject("ack") ?: return
                            val ins = ack.optInt("inserted", 0)
                            val skip = ack.optInt("skipped_dup", 0)
                            onStatusChange("批量同步完成：新增 $ins 条，去重跳过 $skip 条")
                        }
                        "clipboard" -> {
                            val payload = json.optJSONObject("payload") ?: return
                            if (payload.optString("mime") != "text/plain") return
                            val clipText = payload.optString("text")
                            val sha = payload.optString("sha256").ifEmpty {
                                echoGuard.hash("text/plain", clipText.toByteArray(Charsets.UTF_8))
                            }
                            if (echoGuard.shouldSuppress(sha)) return
                            echoGuard.markIncoming(sha)
                            onRemoteClipboard(clipText)
                        }
                    }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                connected.set(false)
                onConnectionChange(false)
                val msg = t.message.orEmpty()
                val isCertRejected = t is javax.net.ssl.SSLHandshakeException ||
                    (t is javax.net.ssl.SSLException && (
                        msg.contains("certificate", ignoreCase = true) ||
                            msg.contains("bad_certificate", ignoreCase = true) ||
                            msg.contains("unknown_ca", ignoreCase = true) ||
                            msg.contains("alert", ignoreCase = true)
                        ))
                if (isCertRejected) {
                    Log.w("PhoneSync", "mTLS handshake rejected (likely revoked by PC): $msg")
                    wantConnected.set(false)
                    cancelReconnect()
                    onStatusChange("连接被拒（可能已被电脑端吊销，请重新扫码配对）")
                    return
                }
                Log.w("PhoneSync", "WS failure: $msg")
                onEvent("failure: ${t.javaClass.simpleName} $msg")
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                connected.set(false)
                onConnectionChange(false)
                Log.i("PhoneSync", "WS closed: $code $reason")
                onEvent("closed code=$code reason=$reason")
                if (code == 1000) {
                    // Explicit normal closure from peer ("断开（保留配对）"): do not auto-reconnect.
                    wantConnected.set(false)
                    cancelReconnect()
                    onStatusChange("已断开（保留配对，点击重连恢复）")
                    return
                }
                if (wantConnected.get()) {
                    scheduleReconnect()
                }
            }
        })
        webSocket = createdSocket
    }

    private fun scheduleReconnect() {
        if (!wantConnected.get()) return
        cancelReconnect()
        failCount++
        if (failCount > maxAutoRetries) {
            Log.i("PhoneSync", "Auto-reconnect paused after $maxAutoRetries failures")
            onEvent("auto-reconnect paused after $maxAutoRetries failures")
            onStatusChange("未连接（已暂停重连，切网或点连接恢复）")
            return
        }
        val delay = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        onEvent("retry in ${delay}ms ($failCount/$maxAutoRetries)")
        onStatusChange("$clock 断开，${delay / 1000}s 后重试 ($failCount/$maxAutoRetries)")
        val r = Runnable {
            if (wantConnected.get()) openSocket()
        }
        reconnectRunnable = r
        mainHandler.postDelayed(r, delay)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    fun sendClipboard(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > ProtocolConstants.MAX_CLIPBOARD_BYTES) return
        val sha = echoGuard.hash("text/plain", bytes)
        if (echoGuard.shouldSuppress(sha)) return
        echoGuard.markIncoming(sha)
        val sent = webSocket?.send(ProtocolMessages.clipboardEvent(localIdentity.deviceId, text, sha)) ?: false
        if (!sent) {
            // Do not reset backoff or trigger a reconnect storm on clipboard copy.
            Log.d("PhoneSync", "sendClipboard skipped (offline)")
        }
    }

    fun sendClipboardBatch(items: List<QueuedClip>) {
        if (items.isEmpty()) return
        val sent = webSocket?.send(ProtocolMessages.clipboardBatchEvent(localIdentity.deviceId, items)) ?: false
        if (!sent) {
            onStatusChange("批量同步未连接，请先确认与电脑在同一网络")
        }
    }

    fun sendPhotoNew(event: HotPhotoEvent) {
        val sent = webSocket?.send(ProtocolMessages.photoNewEvent(localIdentity.deviceId, event)) ?: false
        if (!sent) {
            Log.d("PhoneSync", "sendPhotoNew skipped (offline)")
        }
    }

    fun disconnect() {
        wantConnected.set(false)
        connected.set(false)
        onConnectionChange(false)
        cancelReconnect()
        runCatching { webSocket?.close(1000, "client closing") }
        webSocket = null
        client?.dispatcher?.executorService?.shutdown()
        client = null
    }
}
