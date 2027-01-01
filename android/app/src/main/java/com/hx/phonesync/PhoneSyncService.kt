package com.hx.phonesync

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.hx.phonesync.media.HotPhotoObserver
import com.hx.phonesync.media.PhoneFileServer
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.sync.ClipboardEchoGuard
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
        const val CHANNEL_ID = "phonesync_fg"
        const val NOTIF_ID = 1001
        @Volatile
        var lastStatus: String = "未启动"
        @Volatile
        var isOnline: Boolean = false
        @Volatile
        var manualDisconnect: Boolean = false
        @Volatile
        var rootStatus: String = "标准模式 / 无障碍可选"
        /** Live hook for the visible screen; may be called from any thread. Null while UI is away. */
        @Volatile
        var stateListener: ((Boolean, String) -> Unit)? = null
    }

    private lateinit var identityManager: DeviceIdentityManager
    private lateinit var syncClient: PhoneSyncClient
    private lateinit var fileServer: PhoneFileServer
    private lateinit var photoObserver: HotPhotoObserver
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var clipStore: PhoneClipboardStore
    private val echoGuard = ClipboardEchoGuard()
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!manualDisconnect) {
                syncClient.reconnectNow()
            }
        }
    }
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isNotEmpty()) {
            val sha = echoGuard.hash("text/plain", text.toByteArray(Charsets.UTF_8))
            clipStore.record(text, sha)
            syncClient.sendClipboard(text)
            WidgetUpdater.updateAll(this)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        identityManager = DeviceIdentityManager(this)
        clipStore = PhoneClipboardStore(this)
        val local = identityManager.ensureLocalIdentity()
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager

        syncClient = PhoneSyncClient(
            identityManager = identityManager,
            localIdentity = local,
            echoGuard = echoGuard,
            onRemoteClipboard = { text ->
                cm.setPrimaryClip(ClipData.newPlainText("PhoneSync", text))
            },
            onStatusChange = { status ->
                lastStatus = status
                updateNotification(status)
                WidgetUpdater.updateAll(this)
                stateListener?.invoke(isOnline, status)
            },
            onConnectionChange = { online ->
                isOnline = online
                WidgetUpdater.updateAll(this)
                stateListener?.invoke(online, lastStatus)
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
        manualDisconnect = prefs.getBoolean("manual_disconnect", false)
        startForeground(NOTIF_ID, buildNotification(lastStatus))
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                DebugLog.log(this, "Conn", "disconnected manual")
                manualDisconnect = true
                prefs.edit().putBoolean("manual_disconnect", true).apply()
                syncClient.disconnect()
                isOnline = false
                lastStatus = "已手动断开"
                updateNotification(lastStatus)
                WidgetUpdater.updateAll(this)
            }
            ACTION_SEND_TEXT -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                android.util.Log.i("PhoneSyncClip", "Service ACTION_SEND_TEXT len=${text.length}")
                DebugLog.log(this, "Service", "ACTION_SEND_TEXT len=${text.length}")
                if (text.isNotEmpty()) {
                    val sha = echoGuard.hash("text/plain", text.toByteArray(Charsets.UTF_8))
                    clipStore.record(text, sha)
                    syncClient.sendClipboard(text)
                }
            }
            ACTION_SYNC_BATCH -> {
                val items = clipStore.loadAll()
                syncClient.sendClipboardBatch(items)
            }
            ACTION_PUSH_CLIPBOARD -> {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    val sha = echoGuard.hash("text/plain", text.toByteArray(Charsets.UTF_8))
                    clipStore.record(text, sha)
                    syncClient.sendClipboard(text)
                }
            }
            else -> {
                manualDisconnect = false
                prefs.edit().putBoolean("manual_disconnect", false).apply()
                val pcIp = intent?.getStringExtra(EXTRA_PC_IP).orEmpty()
                if (pcIp.isNotEmpty()) {
                    syncClient.connect(pcIp, intent?.getStringExtra(EXTRA_TRIGGER) ?: "auto")
                }
                if (!fileServer.isRunning()) {
                    fileServer.start()
                }
                runCatching { photoObserver.register() }
                rootStatus = "标准模式 / 无障碍可选"
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Do not aggressively resurrect via AlarmManager when user swipes the app away.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        DebugLog.log(this, "Conn", "service stopped")
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        runCatching {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.removePrimaryClipChangedListener(clipListener)
        }
        runCatching { photoObserver.unregister() }
        fileServer.stop()
        syncClient.disconnect()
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
