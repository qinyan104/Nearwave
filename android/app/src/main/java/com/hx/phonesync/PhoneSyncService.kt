package com.hx.phonesync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.hx.phonesync.discovery.LanDiscoveryClient
import com.hx.phonesync.media.HotPhotoObserver
import com.hx.phonesync.media.PhoneFileServer
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.sync.ClipboardEchoGuard
import com.hx.phonesync.sync.ConnectionPhase
import com.hx.phonesync.sync.ConnectionSnapshot
import com.hx.phonesync.sync.ConnectionStateStore
import com.hx.phonesync.sync.PhoneClipboardStore
import com.hx.phonesync.sync.PhoneSyncClient

class PhoneSyncService : Service() {

    companion object {
        const val ACTION_START = "com.hx.phonesync.START"
        const val ACTION_DISCONNECT = "com.hx.phonesync.DISCONNECT"
        const val ACTION_PUSH_CLIPBOARD = "com.hx.phonesync.PUSH_CLIPBOARD"
        const val ACTION_SEND_TEXT = "com.hx.phonesync.SEND_TEXT"
        const val ACTION_SYNC_BATCH = "com.hx.phonesync.SYNC_BATCH"
        const val EXTRA_PC_IP = "pc_ip"
        const val EXTRA_TEXT = "text"
        const val EXTRA_TRIGGER = "trigger"
        const val EXTRA_RESET_TLS = "reset_tls"
        const val CHANNEL_ID = "phonesync_fg"
        const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false

        val isOnline: Boolean
            get() = ConnectionStateStore.current.isOnline

        val lastStatus: String
            get() = ConnectionStateStore.current.notificationText()

        val manualDisconnect: Boolean
            get() = ConnectionStateStore.current.isManualPaused
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var identityManager: DeviceIdentityManager
    private lateinit var syncClient: PhoneSyncClient
    private lateinit var fileServer: PhoneFileServer
    private lateinit var photoObserver: HotPhotoObserver
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var clipStore: PhoneClipboardStore
    private val echoGuard = ClipboardEchoGuard()
    @Volatile
    private var lastNotifiedOnline: Boolean? = null
    @Volatile
    private var autoBatchSyncInFlight: Boolean = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
            if (!prefs.getBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)) {
                syncClient.reconnectNow()
            }
        }

        override fun onLost(network: Network) {
            syncClient.onNetworkLost()
        }
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isNotEmpty()) {
            val sha = echoGuard.hash("text/plain", text.toByteArray(Charsets.UTF_8))
            val sent = syncClient.sendClipboard(text)
            clipStore.record(text, sha, synced = sent)
            ConnectionStateStore.bumpClipboardRevision()
            WidgetUpdater.updateAll(this)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        identityManager = DeviceIdentityManager(this)
        clipStore = PhoneClipboardStore(this)
        val local = identityManager.ensureLocalIdentity()
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager

        ConnectionStateStore.restoreFromPrefs(this)

        syncClient = PhoneSyncClient(
            identityManager = identityManager,
            localIdentity = local,
            echoGuard = echoGuard,
            onRemoteClipboard = { text ->
                cm.setPrimaryClip(ClipData.newPlainText("PhoneSync", text))
            },
            onStateChange = { snapshot ->
                val wasOnline = ConnectionStateStore.current.isOnline
                applyState(snapshot)
                if (snapshot.isOnline && !wasOnline) {
                    autoPushPendingOfflineClips()
                }
            },
            onPeerManualDisconnect = { ip ->
                handlePeerManualDisconnect(ip)
            },
            onBatchSyncAck = { inserted, skipped ->
                val wasAuto = autoBatchSyncInFlight
                autoBatchSyncInFlight = false
                clipStore.markAllSynced()
                ConnectionStateStore.bumpClipboardRevision()
                if (!wasAuto) {
                    mainHandler.post {
                        Toast.makeText(this, "批量同步完成：新增 $inserted 条，去重跳过 $skipped 条", Toast.LENGTH_SHORT).show()
                    }
                } else if (inserted > 0) {
                    mainHandler.post {
                        Toast.makeText(this, "已自动补推 $inserted 条离线剪贴板", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onClipboardUpdated = {
                ConnectionStateStore.bumpClipboardRevision()
            },
            onDiscoverPcIp = {
                LanDiscoveryClient.discoverPcIp(local.deviceId)
            },
            onPcIpDiscovered = { newIp ->
                getSharedPreferences("phonesync", MODE_PRIVATE).edit()
                    .putString("pc_ip", newIp)
                    .apply()
            },
            onEvent = { msg -> DebugLog.log(this, "Conn", msg) }
        )
        fileServer = PhoneFileServer(this, identityManager, local)
        photoObserver = HotPhotoObserver(this) { event ->
            syncClient.sendPhotoNew(event)
        }
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching { connectivityManager.registerDefaultNetworkCallback(networkCallback) }
        runCatching { cm.addPrimaryClipChangedListener(clipListener) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        startForeground(NOTIF_ID, buildNotification(ConnectionStateStore.current.notificationText()))

        // Process killed and revived by Android START_STICKY (intent == null):
        // Preserve manual_disconnect strictly and resume from saved pc_ip if not manually paused.
        if (intent == null) {
            val savedIp = prefs.getString("pc_ip", "").orEmpty().trim()
            val manual = prefs.getBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)
            val by = prefs.getString(ConnectionStateStore.PREF_DISCONNECT_BY, "").orEmpty()
            when {
                savedIp.isEmpty() -> {
                    fileServer.stop()
                    applyState(ConnectionSnapshot(phase = ConnectionPhase.UNPAIRED, pcIp = ""))
                }
                manual -> {
                    fileServer.stop()
                    val phase = if (by == ConnectionStateStore.DISCONNECT_BY_PEER) {
                        ConnectionPhase.DISCONNECTED_BY_PEER
                    } else {
                        ConnectionPhase.DISCONNECTED_MANUAL
                    }
                    applyState(ConnectionSnapshot(phase = phase, pcIp = savedIp))
                }
                else -> {
                    fileServer.start()
                    runCatching { photoObserver.register() }
                    syncClient.connect(savedIp, trigger = "restart")
                }
            }
            return START_STICKY
        }

        when (intent.action) {
            ACTION_DISCONNECT -> {
                val savedIp = prefs.getString("pc_ip", "").orEmpty().trim()
                DebugLog.log(this, "Conn", "disconnected manual")
                prefs.edit()
                    .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, true)
                    .putString(ConnectionStateStore.PREF_DISCONNECT_BY, ConnectionStateStore.DISCONNECT_BY_LOCAL)
                    .apply()
                fileServer.stop()
                syncClient.disconnect(notifyPeerManual = true)
                applyState(
                    ConnectionSnapshot(
                        phase = if (savedIp.isNotEmpty()) ConnectionPhase.DISCONNECTED_MANUAL else ConnectionPhase.UNPAIRED,
                        pcIp = savedIp
                    )
                )
            }
            ACTION_SEND_TEXT -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                android.util.Log.i("PhoneSyncClip", "Service ACTION_SEND_TEXT len=${text.length}")
                DebugLog.log(this, "Service", "ACTION_SEND_TEXT len=${text.length}")
                if (text.isNotEmpty()) {
                    val sha = echoGuard.hash("text/plain", text.toByteArray(Charsets.UTF_8))
                    val sent = syncClient.sendClipboard(text)
                    clipStore.record(text, sha, synced = sent)
                    ConnectionStateStore.bumpClipboardRevision()
                }
            }
            ACTION_SYNC_BATCH -> {
                val items = clipStore.loadAll()
                autoBatchSyncInFlight = false
                val sent = syncClient.sendClipboardBatch(items)
                if (!sent) {
                    mainHandler.post {
                        Toast.makeText(this, "批量同步未连接，请先确认与电脑在同一网络", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            ACTION_PUSH_CLIPBOARD -> {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    val sha = echoGuard.hash("text/plain", text.toByteArray(Charsets.UTF_8))
                    val sent = syncClient.sendClipboard(text)
                    clipStore.record(text, sha, synced = sent)
                    ConnectionStateStore.bumpClipboardRevision()
                }
            }
            else -> {
                val trigger = intent.getStringExtra(EXTRA_TRIGGER) ?: "auto"
                val resetTls = intent.getBooleanExtra(EXTRA_RESET_TLS, false)
                val isUserInitiated = trigger == "manual" || trigger == "pair"
                val manual = prefs.getBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)

                // Never let background/boot/pc-hello starts silently clear a manual disconnect.
                if (manual && !isUserInitiated) {
                    val savedIp = prefs.getString("pc_ip", "").orEmpty().trim()
                    val by = prefs.getString(ConnectionStateStore.PREF_DISCONNECT_BY, "").orEmpty()
                    val phase = if (by == ConnectionStateStore.DISCONNECT_BY_PEER) {
                        ConnectionPhase.DISCONNECTED_BY_PEER
                    } else {
                        ConnectionPhase.DISCONNECTED_MANUAL
                    }
                    fileServer.stop()
                    applyState(ConnectionSnapshot(phase = phase, pcIp = savedIp))
                    return START_STICKY
                }

                if (isUserInitiated) {
                    prefs.edit()
                        .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)
                        .remove(ConnectionStateStore.PREF_DISCONNECT_BY)
                        .apply()
                }

                val pcIp = intent.getStringExtra(EXTRA_PC_IP)?.trim()
                    .orEmpty()
                    .ifBlank { prefs.getString("pc_ip", "").orEmpty().trim() }
                if (pcIp.isNotEmpty()) {
                    fileServer.start(restart = resetTls)
                    runCatching { photoObserver.register() }
                    syncClient.connect(pcIp, trigger = trigger, resetTls = resetTls)
                } else {
                    fileServer.stop()
                    applyState(ConnectionSnapshot(phase = ConnectionPhase.UNPAIRED, pcIp = ""))
                }
            }
        }
        return START_STICKY
    }

    private fun autoPushPendingOfflineClips() {
        val pending = clipStore.loadPending()
        if (pending.isEmpty()) return
        autoBatchSyncInFlight = true
        if (!syncClient.sendClipboardBatch(pending)) {
            autoBatchSyncInFlight = false
        }
    }

    private fun handlePeerManualDisconnect(ip: String) {
        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        val savedIp = ip.ifBlank { prefs.getString("pc_ip", "").orEmpty().trim() }
        prefs.edit()
            .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, true)
            .putString(ConnectionStateStore.PREF_DISCONNECT_BY, ConnectionStateStore.DISCONNECT_BY_PEER)
            .apply()
        // Symmetric with local manual disconnect: also stop :48191 file server immediately.
        fileServer.stop()
        applyState(
            ConnectionSnapshot(
                phase = if (savedIp.isNotEmpty()) ConnectionPhase.DISCONNECTED_BY_PEER else ConnectionPhase.UNPAIRED,
                pcIp = savedIp
            )
        )
    }

    private fun applyState(snapshot: ConnectionSnapshot) {
        ConnectionStateStore.update(snapshot)
        updateNotification(snapshot.notificationText())
        WidgetUpdater.updateAll(this)
        val online = snapshot.isOnline
        if (lastNotifiedOnline != online) {
            lastNotifiedOnline = online
            runCatching {
                TileService.requestListeningState(this, ComponentName(this, PushClipboardTileService::class.java))
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        DebugLog.log(this, "Conn", "service stopped")
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        runCatching {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.removePrimaryClipChangedListener(clipListener)
        }
        runCatching { photoObserver.unregister() }
        fileServer.shutdown()
        syncClient.destroy()
        ConnectionStateStore.restoreFromPrefs(this)
        WidgetUpdater.updateAll(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "PhoneSync 后台同步", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PhoneSync 局域网协同")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
