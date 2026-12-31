package com.hx.phonesync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.sync.PcRemoteClient
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Receives text, images, or arbitrary files shared via the Android Share sheet:
 * - plain text -> forwarded to clipboard sync
 * - any file/image/video -> zero-copy streamed over mTLS 1.3 to PC quick-drop (/api/v1/drop)
 *   with a live notification progress bar & MB/s speed indicator.
 */
class ShareReceiverActivity : AppCompatActivity() {

    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action != Intent.ACTION_SEND) {
            finish()
            return
        }

        val mime = intent.type.orEmpty()
        if (mime.startsWith("text/")) {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            if (shared.isNotEmpty()) {
                val svc = Intent(this, PhoneSyncService::class.java).apply {
                    action = PhoneSyncService.ACTION_SEND_TEXT
                    putExtra(PhoneSyncService.EXTRA_TEXT, shared)
                }
                ContextCompat.startForegroundService(this, svc)
                Toast.makeText(this, "已发送到电脑剪贴板", Toast.LENGTH_SHORT).show()
            }
            finish()
            return
        }

        val streamUri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        val pcIp = getSharedPreferences("phonesync", MODE_PRIVATE).getString("pc_ip", "").orEmpty().trim()
        if (streamUri == null || pcIp.isEmpty()) {
            Toast.makeText(
                this,
                if (pcIp.isEmpty()) "请先配对并连接电脑" else "未检测到可分享文件",
                Toast.LENGTH_SHORT
            ).show()
            finish()
            return
        }

        val (fileName, fileSize) = resolveFileMeta(streamUri)
        val appCtx = applicationContext
        val nm = appCtx.getSystemService(NotificationManager::class.java)
        val chId = "phonesync_transfer"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(chId, "PhoneSync 文件传输", NotificationManager.IMPORTANCE_LOW))
        }
        val notifId = (System.currentTimeMillis() and 0x7FFF).toInt() + 2000
        Toast.makeText(appCtx, "正在快传：$fileName", Toast.LENGTH_SHORT).show()

        io.execute {
            val startMs = System.currentTimeMillis()
            var lastNotifMs = 0L
            try {
                val idMgr = DeviceIdentityManager(appCtx)
                val local = idMgr.ensureLocalIdentity()
                val res = PcRemoteClient(idMgr, local).quickDropStream(
                    pcIp = pcIp,
                    fileName = fileName,
                    contentLength = fileSize,
                    openStream = {
                        appCtx.contentResolver.openInputStream(streamUri)
                            ?: error("无法读取分享文件")
                    },
                    onProgress = { done, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastNotifMs < 250L && done < total) return@quickDropStream
                        lastNotifMs = now
                        val sec = ((now - startMs) / 1000.0).coerceAtLeast(0.05)
                        val speed = String.format(Locale.US, "%.1f MB/s", (done / 1048576.0) / sec)
                        val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                        val n = NotificationCompat.Builder(appCtx, chId)
                            .setSmallIcon(android.R.drawable.stat_sys_upload)
                            .setContentTitle("正在快传：$fileName")
                            .setContentText(if (total > 0L) "$pct% · $speed" else speed)
                            .setProgress(100, pct, total <= 0L)
                            .setOngoing(true)
                            .build()
                        nm.notify(notifId, n)
                    }
                )
                res.onSuccess { bytes ->
                    val sec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.05)
                    val avg = String.format(Locale.US, "%.1f MB/s", (bytes / 1048576.0) / sec)
                    val doneNotif = NotificationCompat.Builder(appCtx, chId)
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setContentTitle("快传完成：$fileName")
                        .setContentText("已保存到电脑 常用文件/快传（均速 $avg）")
                        .setAutoCancel(true)
                        .build()
                    nm.notify(notifId, doneNotif)
                }.onFailure { err ->
                    val failNotif = NotificationCompat.Builder(appCtx, chId)
                        .setSmallIcon(android.R.drawable.stat_notify_error)
                        .setContentTitle("快传失败：$fileName")
                        .setContentText(err.message ?: "网络异常")
                        .setAutoCancel(true)
                        .build()
                    nm.notify(notifId, failNotif)
                }
            } catch (t: Throwable) {
                val failNotif = NotificationCompat.Builder(appCtx, chId)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("快传异常：$fileName")
                    .setContentText(t.message ?: "未知错误")
                    .setAutoCancel(true)
                    .build()
                nm.notify(notifId, failNotif)
            }
        }
        finish()
    }

    private fun resolveFileMeta(uri: Uri): Pair<String, Long> {
        var name = "shared_${System.currentTimeMillis()}"
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) {
                    cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }
}
