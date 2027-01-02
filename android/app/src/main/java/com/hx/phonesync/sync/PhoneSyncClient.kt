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
 * with fast bidirectional heartbeats, immediate network-loss probing, and
 * atomic [ConnectionSnapshot] emissions.
 */
class PhoneSyncClient(
    private val identityManager: DeviceIdentityManager,
    private val localIdentity: LocalIdentity,
    private val echoGuard: ClipboardEchoGuard,
    private val onRemoteClipboard: (String) -> Unit,
    private val onStateChange: (ConnectionSnapshot) -> Unit = {},
    private val onPeerManualDisconnect: (pcIp: String) -> Unit = {},
    private val onBatchSyncAck: (inserted: Int, skipped: Int) -> Unit = { _, _ -> },
    private val onClipboardUpdated: () -> Unit = {},
    private val onDiscoverPcIp: (() -> String?)? = null,
    private val onPcIpDiscovered: (String) -> Unit = {},
    /** Connection lifecycle trace (DebugLog), so a silent drop can be dated afterwards. */
    private val onEvent: (String) -> Unit = {}
) {
    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val HEARTBEAT_TIMEOUT_MS = 13_000L
        private const val WATCHDOG_TICK_MS = 3_000L
        private const val NETWORK_LOST_PROBE_TIMEOUT_MS = 2_500L
    }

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
    private var watchdogRunnable: Runnable? = null
    private var netLostProbeRunnable: Runnable? = null
    private val discoveryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile
    private var discoveryAttemptedThisCycle = false
    /** Last time a socket was actually opened — guards against duplicate auto attempts. */
    @Volatile
    private var lastAttemptAt = 0L
    /** Last time any valid frame/message arrived from the PC on the active socket. */
    @Volatile
    private var lastActivityAt = 0L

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

    /** Clears the cached mTLS OkHttpClient so a newly paired PC certificate takes effect immediately. */
    fun resetClient() {
        val old = client
        client = null
        runCatching { old?.connectionPool?.evictAll() }
    }

    fun connect(pcIp: String, trigger: String = "auto", resetTls: Boolean = false) {
        if (pcIp.isBlank()) return
        val newIp = pcIp.trim()
        val isUserInitiated = trigger == "manual" || trigger == "pair"
        if (resetTls) {
            resetClient()
        }
        if (!resetTls && connected.get() && targetIp == newIp && webSocket != null) {
            return
        }
        // Repeated automatic ACTION_START while a socket is already opening must not stack attempts,
        // but an explicit manual/pair tap always overrides any in-flight attempt or backoff immediately.
        if (!isUserInitiated && targetIp == newIp && System.currentTimeMillis() - lastAttemptAt < 1500L) {
            onEvent("connect ignored (attempt in flight) ip=$newIp")
            return
        }
        targetIp = newIp
        wantConnected.set(true)
        failCount = 0
        backoffMs = 2000L
        discoveryAttemptedThisCycle = false
        onEvent("connect ip=$newIp trigger=$trigger")
        openSocket()
    }

    /** Called when the default network becomes available (Wi-Fi <-> cellular, hotspot). */
    fun reconnectNow() {
        if (!wantConnected.get() || targetIp.isBlank()) return
        if (connected.get() && webSocket != null) return
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < 3_500L) {
            onEvent("network reconnect ignored (recent attempt)")
            return
        }
        cancelReconnect()
        if (failCount > maxAutoRetries) {
            failCount = 0
            backoffMs = 2000L
        }
        onEvent("network reconnect")
        openSocket()
    }

    /**
     * Called when Android reports a network loss. Instead of blindly dropping (a secondary
     * interface may have dropped while Wi-Fi is still healthy) or waiting 15-30s for OkHttp ping,
     * send an immediate ping probe and verify a response within 2.5 seconds.
     */
    fun onNetworkLost() {
        val ws = webSocket ?: return
        if (!connected.get()) return
        val probeSentAt = System.currentTimeMillis()
        val sent = runCatching { ws.send(ProtocolMessages.pingEvent(localIdentity.deviceId)) }.getOrDefault(false)
        if (!sent) {
            forceDropDeadSocket(ws, "网络已断开")
            return
        }
        netLostProbeRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (ws === webSocket && connected.get() && lastActivityAt < probeSentAt) {
                forceDropDeadSocket(ws, "网络已断开")
            }
        }
        netLostProbeRunnable = r
        mainHandler.postDelayed(r, NETWORK_LOST_PROBE_TIMEOUT_MS)
    }

    private fun forceDropDeadSocket(ws: WebSocket, reason: String) {
        if (ws !== webSocket) return
        webSocket = null
        connected.set(false)
        stopWatchdog()
        runCatching { ws.cancel() }
        onEvent("failure: HeartbeatTimeout $reason")
        if (wantConnected.get()) {
            scheduleReconnect(reason)
        }
    }

    private fun openSocket() {
        val ip = targetIp
        val pcCert = identityManager.loadTrustedPcCert() ?: run {
            wantConnected.set(false)
            onStateChange(ConnectionSnapshot(phase = ConnectionPhase.UNPAIRED, pcIp = ""))
            return
        }
        cancelReconnect()
        stopWatchdog()
        lastAttemptAt = System.currentTimeMillis()
        onEvent("openSocket ip=$ip")
        val old = webSocket
        webSocket = null
        connected.set(false)
        runCatching { old?.cancel() }

        val ok = client ?: run {
            val (ctx, tm) = identityManager.buildPinnedSSLContext(localIdentity, pcCert)
            OkHttpClient.Builder()
                .sslSocketFactory(ctx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .pingInterval(5, TimeUnit.SECONDS)
                .connectTimeout(4, TimeUnit.SECONDS)
                .build().also { client = it }
        }

        val req = Request.Builder()
            .url("wss://$ip:${ProtocolConstants.CONTROL_PORT}/ws/v1/sync")
            .build()

        onStateChange(
            ConnectionSnapshot(
                phase = if (failCount > 0) ConnectionPhase.RECONNECTING else ConnectionPhase.CONNECTING,
                pcIp = ip,
                retryAttempt = failCount,
                maxRetries = maxAutoRetries
            )
        )

        val peerDisconnectHandled = AtomicBoolean(false)
        var createdSocket: WebSocket? = null
        createdSocket = ok.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) return
                connected.set(true)
                failCount = 0
                backoffMs = 2000L
                discoveryAttemptedThisCycle = false
                lastActivityAt = System.currentTimeMillis()
                startWatchdog(ws)
                Log.i("PhoneSync", "mTLS WS connected to $ip")
                onEvent("connected ip=$ip")
                onStateChange(ConnectionSnapshot(phase = ConnectionPhase.CONNECTED, pcIp = ip))
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                lastActivityAt = System.currentTimeMillis()
                runCatching {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "ping" -> {
                            val pingId = json.optString("id")
                            ws.send(ProtocolMessages.pongEvent(localIdentity.deviceId, pingId))
                        }
                        "pong" -> {
                            // Activity timestamp already updated above.
                        }
                        "disconnect" -> {
                            if (peerDisconnectHandled.compareAndSet(false, true)) {
                                handlePeerNormalClosure(ws, ip, json.optString("reason", "manual"))
                            }
                        }
                        "clipboard_batch_ack" -> {
                            val ack = json.optJSONObject("ack") ?: return
                            val ins = ack.optInt("inserted", 0)
                            val skip = ack.optInt("skipped_dup", 0)
                            onBatchSyncAck(ins, skip)
                        }
                        "clipboard_updated" -> {
                            onClipboardUpdated()
                        }
                        "backup_updated" -> {
                            BackupSyncEvents.notifyChanged()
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
                            onClipboardUpdated()
                        }
                    }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                webSocket = null
                connected.set(false)
                stopWatchdog()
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
                    onEvent("revoked: $msg")
                    onStateChange(
                        ConnectionSnapshot(
                            phase = ConnectionPhase.REVOKED,
                            pcIp = ip,
                            reason = "证书校验未通过"
                        )
                    )
                    return
                }
                Log.w("PhoneSync", "WS failure: $msg")
                onEvent("failure: ${t.javaClass.simpleName} $msg")
                if (wantConnected.get()) {
                    scheduleReconnect(shortFailureReason(t))
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                if (code == 1000) {
                    if (peerDisconnectHandled.compareAndSet(false, true)) {
                        handlePeerNormalClosure(ws, ip, reason.ifBlank { "manual" })
                    }
                    return
                }
                webSocket = null
                connected.set(false)
                stopWatchdog()
                Log.i("PhoneSync", "WS closed: $code $reason")
                onEvent("closed code=$code reason=$reason")
                if (wantConnected.get()) {
                    scheduleReconnect("连接已关闭 ($code)")
                }
            }
        })
        webSocket = createdSocket
    }

    private fun handlePeerNormalClosure(ws: WebSocket, ip: String, reason: String) {
        webSocket = null
        connected.set(false)
        wantConnected.set(false)
        cancelReconnect()
        stopWatchdog()
        runCatching { ws.close(1000, "ack") }
        Log.i("PhoneSync", "Peer requested normal disconnect: $reason")
        onEvent("closed code=1000 reason=$reason")
        onPeerManualDisconnect(ip)
    }

    private fun startWatchdog(ws: WebSocket) {
        stopWatchdog()
        val r = object : Runnable {
            override fun run() {
                if (ws !== webSocket || !connected.get()) return
                val idleMs = System.currentTimeMillis() - lastActivityAt
                if (idleMs > HEARTBEAT_TIMEOUT_MS) {
                    forceDropDeadSocket(ws, "心跳超时")
                    return
                }
                if (idleMs >= HEARTBEAT_INTERVAL_MS) {
                    val ok = runCatching { ws.send(ProtocolMessages.pingEvent(localIdentity.deviceId)) }.getOrDefault(false)
                    if (!ok) {
                        forceDropDeadSocket(ws, "连接已断开")
                        return
                    }
                }
                mainHandler.postDelayed(this, WATCHDOG_TICK_MS)
            }
        }
        watchdogRunnable = r
        mainHandler.postDelayed(r, WATCHDOG_TICK_MS)
    }

    private fun stopWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
        netLostProbeRunnable?.let { mainHandler.removeCallbacks(it) }
        netLostProbeRunnable = null
    }

    private fun shortFailureReason(t: Throwable): String = when {
        t is java.net.SocketTimeoutException -> "响应超时"
        t is java.net.ConnectException -> "无法连上电脑"
        t is java.io.EOFException -> "连接被重置"
        else -> "网络异常"
    }

    private fun scheduleReconnect(reason: String) {
        if (!wantConnected.get()) return
        cancelReconnect()
        failCount++
        val ip = targetIp
        if (failCount > maxAutoRetries) {
            Log.i("PhoneSync", "Auto-reconnect paused after $maxAutoRetries failures")
            onEvent("auto-reconnect paused after $maxAutoRetries failures")
            onStateChange(
                ConnectionSnapshot(
                    phase = ConnectionPhase.RETRY_PAUSED,
                    pcIp = ip,
                    retryAttempt = maxAutoRetries,
                    maxRetries = maxAutoRetries,
                    reason = reason
                )
            )
            return
        }
        val delay = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        val delaySec = (delay / 1000L).toInt().coerceAtLeast(1)
        onEvent("retry in ${delay}ms ($failCount/$maxAutoRetries)")
        onStateChange(
            ConnectionSnapshot(
                phase = ConnectionPhase.RECONNECTING,
                pcIp = ip,
                retryAttempt = failCount,
                maxRetries = maxAutoRetries,
                nextRetryDelaySec = delaySec,
                reason = reason
            )
        )
        val r = Runnable {
            if (wantConnected.get()) openSocket()
        }
        reconnectRunnable = r
        mainHandler.postDelayed(r, delay)

        // If the PC's DHCP IP changed on Wi-Fi, quietly run one UDP :48194 probe on the 2nd failure
        // and switch immediately if a new IP responds.
        if (failCount == 2 && !discoveryAttemptedThisCycle && onDiscoverPcIp != null) {
            discoveryAttemptedThisCycle = true
            val discover = onDiscoverPcIp
            discoveryExecutor.execute {
                val found = runCatching { discover.invoke() }.getOrNull()?.trim().orEmpty()
                if (found.isNotEmpty() && found != targetIp && wantConnected.get()) {
                    mainHandler.post {
                        if (!wantConnected.get() || found == targetIp) return@post
                        val oldIp = targetIp
                        targetIp = found
                        failCount = 0
                        backoffMs = 2000L
                        onEvent("discovered new ip=$found (was $oldIp)")
                        onPcIpDiscovered(found)
                        openSocket()
                    }
                }
            }
        }
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    fun sendClipboard(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > ProtocolConstants.MAX_CLIPBOARD_BYTES) return false
        val sha = echoGuard.hash("text/plain", bytes)
        if (echoGuard.shouldSuppress(sha)) return true
        echoGuard.markIncoming(sha)
        val sent = webSocket?.send(ProtocolMessages.clipboardEvent(localIdentity.deviceId, text, sha)) ?: false
        if (!sent) {
            Log.d("PhoneSync", "sendClipboard skipped (offline)")
        }
        return sent
    }

    fun sendClipboardBatch(items: List<QueuedClip>): Boolean {
        if (items.isEmpty()) return false
        return webSocket?.send(ProtocolMessages.clipboardBatchEvent(localIdentity.deviceId, items)) ?: false
    }

    fun sendPhotoNew(event: HotPhotoEvent) {
        val sent = webSocket?.send(ProtocolMessages.photoNewEvent(localIdentity.deviceId, event)) ?: false
        if (!sent) {
            Log.d("PhoneSync", "sendPhotoNew skipped (offline)")
        }
    }

    /**
     * Gracefully disconnects without tearing down the reusable OkHttpClient pool so
     * the close frame flushes cleanly and subsequent manual reconnects are instant.
     */
    fun disconnect(notifyPeerManual: Boolean = true) {
        wantConnected.set(false)
        connected.set(false)
        cancelReconnect()
        stopWatchdog()
        val old = webSocket
        webSocket = null
        if (old != null) {
            if (notifyPeerManual) {
                runCatching { old.send(ProtocolMessages.disconnectEvent(localIdentity.deviceId, "manual")) }
            }
            runCatching { old.close(1000, "client closing") }
        }
    }

    /** Final teardown called from Service.onDestroy(). */
    fun destroy() {
        disconnect(notifyPeerManual = false)
        runCatching { discoveryExecutor.shutdownNow() }
        val ok = client
        client = null
        runCatching { ok?.dispatcher?.executorService?.shutdown() }
    }
}
