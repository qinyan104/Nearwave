package com.hx.phonesync

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.hx.phonesync.compose.AppTab
import com.hx.phonesync.compose.PhoneSyncApp
import com.hx.phonesync.compose.SettingsSubPage
import com.hx.phonesync.compose.TransferProgressState
import com.hx.phonesync.compose.formatSize
import com.hx.phonesync.discovery.LanDiscoveryClient
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.security.LocalIdentity
import com.hx.phonesync.sync.ClipboardEchoGuard
import com.hx.phonesync.sync.ConnectionPhase
import com.hx.phonesync.sync.ConnectionSnapshot
import com.hx.phonesync.sync.ConnectionStateStore
import com.hx.phonesync.sync.Hashing
import com.hx.phonesync.sync.SilentReadDedup
import com.hx.phonesync.sync.PcDrive
import com.hx.phonesync.sync.PcFsEntry
import com.hx.phonesync.sync.PcRemoteClient
import com.hx.phonesync.sync.ClipboardAccessibilityService
import com.hx.phonesync.sync.PhoneClipboardStore
import com.hx.phonesync.sync.PhoneSyncClient
import com.hx.phonesync.sync.RemoteClipboardEntry
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class MainActivity : AppCompatActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var identityManager: DeviceIdentityManager
    private lateinit var localIdentity: LocalIdentity
    private lateinit var clipStore: PhoneClipboardStore
    private lateinit var remoteClient: PcRemoteClient
    private val thumbDir: File by lazy { File(cacheDir, "clip_thumbs").apply { mkdirs() } }

    // Reactive Compose state
    private var selectedTab by mutableStateOf(AppTab.HOME)
    private var settingsSubPage by mutableStateOf(SettingsSubPage.NONE)
    private var colorMode by mutableIntStateOf(0)
    private var enableMonet by mutableStateOf(false)
    private var enableBlur by mutableStateOf(true)
    private var floatingNavBar by mutableStateOf(false)
    private var pcIp by mutableStateOf("")
    private var pcName by mutableStateOf("")
    private var pcWallpaperBitmap by mutableStateOf<Bitmap?>(null)
    private var cacheCount by mutableIntStateOf(0)
    private var a11yEnabled by mutableStateOf(false)
    private var a11yReady by mutableStateOf(false)
    private var overlayReady by mutableStateOf(false)
    private var catchupEnabled by mutableStateOf(true)
    private var lastAutoConnectAt = 0L
    private val connectGeneration = AtomicLong(0L)

    private val isOnlineNow: Boolean
        get() = ConnectionStateStore.current.isOnline

    private var clipItems by mutableStateOf<List<RemoteClipboardEntry>>(emptyList())
    private var searchClipItems by mutableStateOf<List<RemoteClipboardEntry>?>(null)
    private var clipQuery by mutableStateOf("")
    private var clipFilter by mutableStateOf("all")
    private var clipRefreshing by mutableStateOf(false)
    private val clipReqGen = AtomicLong(0L)

    private var currentPath by mutableStateOf("")
    private var drives by mutableStateOf<List<PcDrive>>(emptyList())
    private var fsEntries by mutableStateOf<List<PcFsEntry>>(emptyList())
    private var fsError by mutableStateOf<String?>(null)
    private var fsRefreshing by mutableStateOf(false)
    private var transferProgress by mutableStateOf<TransferProgressState?>(null)
    private var showPairDialog by mutableStateOf(false)

    private val uploadPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) uploadUriToCurrentDir(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        identityManager = DeviceIdentityManager(this)
        clipStore = PhoneClipboardStore(this)
        localIdentity = try {
            identityManager.ensureLocalIdentity()
        } catch (t: Throwable) {
            Toast.makeText(this, "证书初始化失败: ${t.message}", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        remoteClient = PcRemoteClient(identityManager, localIdentity)

        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        if (prefs.getBoolean("root_mode", false)) {
            prefs.edit().putBoolean("root_mode", false).apply()
        }
        pcIp = prefs.getString("pc_ip", "").orEmpty().trim()
        pcName = prefs.getString("pc_name", "").orEmpty().trim()
        val cachedWp = File(filesDir, "pc_wallpaper.jpg")
        if (cachedWp.exists()) {
            pcWallpaperBitmap = runCatching { BitmapFactory.decodeFile(cachedWp.absolutePath) }.getOrNull()
        }
        a11yEnabled = prefs.getBoolean("a11y_sync_enabled", false)
        catchupEnabled = prefs.getBoolean("a11y_catchup_enabled", true)
        colorMode = prefs.getInt("color_mode", 0)
        enableMonet = prefs.getBoolean("enable_monet", false)
        enableBlur = prefs.getBoolean("enable_blur", true)
        floatingNavBar = prefs.getBoolean("floating_nav_bar", false)
        if (!PhoneSyncService.isRunning) {
            ConnectionStateStore.restoreFromPrefs(this)
        }
        syncRuntimeState()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    settingsSubPage != SettingsSubPage.NONE -> {
                        settingsSubPage = SettingsSubPage.NONE
                    }
                    selectedTab == AppTab.FILES && currentPath.isNotEmpty() -> {
                        goUpDir()
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        setContent {
            val connState by ConnectionStateStore.state.collectAsState()
            val clipRev by ConnectionStateStore.clipboardRevision.collectAsState()
            LaunchedEffect(connState.phase, connState.pcIp) {
                if (connState.pcIp.isNotBlank() && connState.pcIp != pcIp) {
                    pcIp = connState.pcIp
                    remoteClient.resetClient()
                }
                if (connState.isOnline) {
                    refreshPcNameIfNeeded()
                    syncWallpapersIfNeeded()
                    if (selectedTab == AppTab.HOME || selectedTab == AppTab.CLIPBOARD) loadClipboard()
                    if (selectedTab == AppTab.FILES) loadFiles(currentPath)
                } else if (selectedTab == AppTab.HOME) {
                    loadClipboard()
                }
            }
            LaunchedEffect(clipRev) {
                cacheCount = runCatching { clipStore.pendingCount() }.getOrDefault(0)
                if (selectedTab == AppTab.HOME || selectedTab == AppTab.CLIPBOARD) loadClipboard()
            }
            PhoneSyncApp(
                selectedTab = selectedTab,
                onSelectTab = { tab ->
                    selectedTab = tab
                    if (tab != AppTab.SETTINGS) settingsSubPage = SettingsSubPage.NONE
                    if (tab == AppTab.CLIPBOARD) loadClipboard()
                    if (tab == AppTab.FILES) loadFiles(currentPath)
                },
                settingsSubPage = settingsSubPage,
                onSetSettingsSubPage = { settingsSubPage = it },
                colorMode = colorMode,
                onColorModeChange = { mode ->
                    colorMode = mode
                    prefs.edit().putInt("color_mode", mode).apply()
                },
                enableMonet = enableMonet,
                onEnableMonetChange = { enabled ->
                    enableMonet = enabled
                    prefs.edit().putBoolean("enable_monet", enabled).apply()
                },
                enableBlur = enableBlur,
                onEnableBlurChange = { enabled ->
                    enableBlur = enabled
                    prefs.edit().putBoolean("enable_blur", enabled).apply()
                },
                floatingNavBar = floatingNavBar,
                onFloatingNavBarChange = { enabled ->
                    floatingNavBar = enabled
                    prefs.edit().putBoolean("floating_nav_bar", enabled).apply()
                },
                connState = connState,
                pcIp = pcIp,
                pcName = pcName,
                pcWallpaper = pcWallpaperBitmap,
                cacheCount = cacheCount,
                a11yEnabled = a11yEnabled,
                a11yReady = a11yReady,
                overlayReady = overlayReady,
                catchupEnabled = catchupEnabled,
                deviceId = localIdentity.deviceId,
                fingerprint = localIdentity.fingerprint,
                recentClips = clipItems,
                clipItems = if (clipQuery.isNotBlank()) (searchClipItems ?: clipItems) else clipItems,
                clipQuery = clipQuery,
                onClipQueryChange = { q ->
                    clipQuery = q
                    if (q.isBlank()) {
                        searchClipItems = null
                    } else {
                        loadClipboard()
                    }
                },
                clipFilter = clipFilter,
                onClipFilterChange = { f ->
                    // Pure instant in-memory filter on full clipItems (no network round-trip / empty flash)
                    clipFilter = f
                },
                clipRefreshing = clipRefreshing,
                onClipRefresh = { loadClipboard(userInitiated = true) },
                thumbDir = thumbDir,
                loadThumbBytes = ::loadThumb,
                currentPath = currentPath,
                drives = drives,
                fsEntries = fsEntries,
                fsError = fsError,
                fsRefreshing = fsRefreshing,
                transferProgress = transferProgress,
                showPairDialog = showPairDialog,
                onDismissPairDialog = { showPairDialog = false },
                onPushNow = ::pushCurrentClipboard,
                onDisconnect = ::doDisconnect,
                onReconnect = ::doReconnect,
                onDiscoverReconnect = ::discoverAndReconnect,
                onBatchSync = ::batchSync,
                onPair = ::doPair,
                onSaveIpAndReconnect = { ip ->
                    if (ip.isNotEmpty()) {
                        connectGeneration.incrementAndGet()
                        prefs.edit()
                            .putString("pc_ip", ip)
                            .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)
                            .remove(ConnectionStateStore.PREF_DISCONNECT_BY)
                            .apply()
                        pcIp = ip
                        remoteClient.resetClient()
                        startSyncService(ip, trigger = "manual")
                        toast("已尝试重连 $ip")
                    } else {
                        toast("请填写电脑 IP")
                    }
                },
                onClipTap = ::onClipTap,
                onClipDownload = ::downloadClipMedia,
                onClipCopy = ::copyClipText,
                onClipPin = ::togglePinClip,
                onClipDelete = ::deleteClip,
                onFsNavigate = ::loadFiles,
                onFsGoUp = ::goUpDir,
                onFsRefresh = { loadFiles(currentPath, userInitiated = true) },
                onFsDownload = ::downloadPcFile,
                onFsUploadClick = {
                    if (currentPath.isEmpty()) toast("请先进入一个磁盘目录再上传")
                    else uploadPicker.launch("*/*")
                },
                onFsMkdir = ::mkdirOnPc,
                onToggleA11y = { enabled ->
                    a11yEnabled = enabled
                    prefs.edit().putBoolean("a11y_sync_enabled", enabled).apply()
                    if (enabled && !ClipboardAccessibilityService.isEnabledInSettings(this)) {
                        toast("请先在系统设置中开启「咫尺剪贴板自动同步」无障碍服务")
                    } else if (enabled && !ClipboardAccessibilityService.canDrawOverlays(this)) {
                        toast("请同时开启「显示在其他应用上层」悬浮窗权限")
                    } else {
                        toast(if (enabled) "已开启无障碍自动剪贴板（实验）" else "已暂停无障碍自动剪贴板")
                    }
                    syncRuntimeState()
                },
                onOpenA11ySettings = {
                    runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        .onFailure { toast("无法打开无障碍设置") }
                },
                onToggleCatchup = { enabled ->
                    catchupEnabled = enabled
                    prefs.edit().putBoolean("a11y_catchup_enabled", enabled).apply()
                    toast(if (enabled) "已开启解锁补采" else "已关闭解锁补采")
                    syncRuntimeState()
                },
                onOpenOverlaySettings = {
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                        )
                    }.onFailure { toast("无法打开悬浮窗设置") }
                },
                onEditPcIp = { showPairDialog = true },
                onUnpair = ::doUnpair,
                onRequestPermissions = ::requestNeededPermissions,
                onWidgetHint = { toast("长按手机桌面 → 添加小组件 → 搜索 PhoneSync") }
            )
        }
        WidgetUpdater.updateAll(this)
    }

    override fun onResume() {
        super.onResume()
        if (!PhoneSyncService.isRunning) {
            ConnectionStateStore.restoreFromPrefs(this)
        }
        syncRuntimeState()
        if (isOnlineNow) {
            refreshPcNameIfNeeded()
            syncWallpapersIfNeeded()
        }
        catchupClipboardOnForeground()
        maybeAutoConnectOnForeground()
        if (selectedTab == AppTab.HOME || selectedTab == AppTab.CLIPBOARD) loadClipboard()
    }

    /**
     * Opening the app is a good moment to try one direct connection if we are not connected yet
     * (after a reboot, a dead process, or a network that came back). Skipped when the user chose
     * 断开 (locally or from PC), or if a connection attempt is already active.
     */
    private fun maybeAutoConnectOnForeground() {
        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        if (prefs.getBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)) return
        val cur = ConnectionStateStore.current
        if (cur.isOnline || cur.isManualPaused || cur.phase == ConnectionPhase.CONNECTING || cur.phase == ConnectionPhase.REVOKED) return
        val saved = prefs.getString("pc_ip", "").orEmpty().trim()
        if (saved.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastAutoConnectAt < 5_000L) return
        lastAutoConnectAt = now
        startSyncService(saved, trigger = "app")
    }

    /**
     * Last-resort catch-up: while we are in the foreground we may read the clipboard directly,
     * so anything the accessibility triggers missed still gets pushed when the user opens the app.
     * Deduped against the last read so nothing is pushed twice.
     */
    private fun catchupClipboardOnForeground() {
        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        if (!prefs.getBoolean("a11y_sync_enabled", false)) return
        val text = runCatching {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        if (text.isEmpty()) return
        val dedup = SilentReadDedup(prefs.getString("last_focus_read_hash", ""))
        if (!dedup.shouldPush(text, silent = true)) return
        prefs.edit().putString("last_focus_read_hash", Hashing.sha256Hex(text)).apply()
        sendTextToService(text)
    }

    override fun onPause() {
        super.onPause()
    }

    private fun syncRuntimeState() {
        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        a11yEnabled = prefs.getBoolean("a11y_sync_enabled", false)
        a11yReady = ClipboardAccessibilityService.isEnabledInSettings(this)
        overlayReady = ClipboardAccessibilityService.canDrawOverlays(this)
        catchupEnabled = prefs.getBoolean("a11y_catchup_enabled", true)
        cacheCount = runCatching { clipStore.pendingCount() }.getOrDefault(0)
        val saved = prefs.getString("pc_ip", "").orEmpty().trim()
        if (saved.isNotEmpty() && saved != pcIp) pcIp = saved
    }

    private fun loadClipboard(userInitiated: Boolean = false) {
        val ip = pcIp
        val q = clipQuery.trim()
        val gen = clipReqGen.incrementAndGet()
        if (ip.isNotEmpty() && isOnlineNow) {
            if (userInitiated) clipRefreshing = true
            io.execute {
                val limit = if (q.isEmpty()) 160 else 100
                // Always fetch across all sources ("all") so switching 全部/手机/电脑 is 0ms local filtering
                val res = remoteClient.fetchClipboard(ip, q, "all", limit)
                runOnUiThread {
                    if (clipReqGen.get() != gen) return@runOnUiThread
                    clipRefreshing = false
                    res.onSuccess { list ->
                        if (q.isEmpty()) {
                            clipItems = list
                            searchClipItems = null
                        } else {
                            searchClipItems = list
                        }
                    }.onFailure {
                        if (q.isEmpty()) {
                            clipItems = localFallbackClips("")
                            searchClipItems = null
                        } else {
                            searchClipItems = localFallbackClips(q)
                        }
                    }
                }
            }
        } else {
            clipRefreshing = false
            if (q.isEmpty()) {
                clipItems = localFallbackClips("")
                searchClipItems = null
            } else {
                searchClipItems = localFallbackClips(q)
            }
        }
    }

    private fun localFallbackClips(query: String): List<RemoteClipboardEntry> {
        val q = query.lowercase()
        return runCatching { clipStore.loadAll() }.getOrDefault(emptyList())
            .filter { q.isEmpty() || it.text.lowercase().contains(q) }
            .take(80)
            .mapIndexed { idx, it ->
                RemoteClipboardEntry(
                    id = -(idx + 1L),
                    isPhone = true,
                    mime = "text/plain",
                    text = it.text,
                    sizeBytes = it.sizeBytes,
                    pinned = false,
                    updatedAt = 0L
                )
            }
    }

    private fun loadThumb(id: Long, diskFile: File, onReady: (Bitmap?) -> Unit) {
        val ip = pcIp
        if (ip.isEmpty() || id <= 0L) {
            onReady(null)
            return
        }
        io.execute {
            val bmp = remoteClient.fetchClipboardMediaBytes(ip, id)
                .getOrNull()
                ?.let { bytes ->
                    decodeThumbnail(bytes, 480)?.also { b ->
                        try {
                            diskFile.outputStream().use { out ->
                                b.compress(Bitmap.CompressFormat.JPEG, 82, out)
                            }
                            pruneThumbCache()
                        } catch (_: Throwable) {}
                    }
                }
            runOnUiThread { onReady(bmp) }
        }
    }

    private fun pruneThumbCache() {
        val files = thumbDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        var remaining = files.size
        for (f in files) {
            if (remaining <= 100 && total <= 50L * 1024L * 1024L) break
            val len = f.length()
            if (f.delete()) {
                total -= len
                remaining--
            }
        }
    }

    private fun decodeThumbnail(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        return runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    private fun onClipTap(entry: RemoteClipboardEntry) {
        when {
            entry.mime.startsWith("image/", ignoreCase = true) -> downloadClipMedia(entry)
            entry.mime.equals("file/ref", ignoreCase = true) -> {
                copyClipText(entry)
                toast("已复制文件名，长按可保存或置顶")
            }
            else -> copyClipText(entry)
        }
    }

    private fun copyClipText(entry: RemoteClipboardEntry) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("PhoneSync", entry.text))
        if (!isOnlineNow && entry.id < 0L) {
            sendTextToService(entry.text)
        }
        toast("已复制到本机剪贴板")
    }

    private fun downloadClipMedia(entry: RemoteClipboardEntry) {
        val ip = pcIp
        if (ip.isEmpty() || entry.id <= 0L) return
        val safeName = entry.text.ifBlank { "image_${entry.id}.png" }
        val destFile = File(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PhoneSync"),
            safeName
        )
        toast("正在保存：$safeName")
        io.execute {
            val res = remoteClient.downloadClipboardMediaToFile(ip, entry.id, destFile)
            runOnUiThread {
                res.onSuccess { bytes -> toast("已保存到 Download/PhoneSync/$safeName（${formatSize(bytes)}）") }
                    .onFailure { toast("保存失败：${it.message}") }
            }
        }
    }

    private fun togglePinClip(entry: RemoteClipboardEntry) {
        val ip = pcIp
        if (ip.isEmpty() || entry.id <= 0L) return
        io.execute {
            val res = remoteClient.pinClipboard(ip, entry.id)
            runOnUiThread {
                res.onSuccess { pinned ->
                    toast(if (pinned) "已置顶" else "已取消置顶")
                    loadClipboard()
                }.onFailure { toast("操作失败：${it.message}") }
            }
        }
    }

    private fun deleteClip(entry: RemoteClipboardEntry) {
        val ip = pcIp
        if (ip.isEmpty() || entry.id <= 0L) return
        io.execute {
            val res = remoteClient.deleteClipboard(ip, entry.id)
            runOnUiThread {
                res.onSuccess {
                    try { File(thumbDir, "${entry.id}.jpg").delete() } catch (_: Throwable) {}
                    toast("已删除")
                    loadClipboard()
                }.onFailure { toast("删除失败：${it.message}") }
            }
        }
    }

    private fun loadFiles(path: String, userInitiated: Boolean = false) {
        val ip = pcIp
        if (ip.isEmpty() || !isOnlineNow) {
            fsRefreshing = false
            fsError = null
            drives = emptyList()
            fsEntries = emptyList()
            return
        }
        fsError = null
        currentPath = path
        if (userInitiated) fsRefreshing = true
        if (path.isEmpty()) {
            io.execute {
                val res = remoteClient.listDrives(ip)
                runOnUiThread {
                    fsRefreshing = false
                    res.onSuccess { drives = it }
                        .onFailure { fsError = "读取磁盘失败：${it.message}" }
                }
            }
        } else {
            io.execute {
                val res = remoteClient.listDir(ip, path)
                runOnUiThread {
                    fsRefreshing = false
                    res.onSuccess { fsEntries = it }
                        .onFailure { fsError = "打开目录失败：${it.message}" }
                }
            }
        }
    }

    private fun goUpDir() {
        val p = currentPath.trimEnd('\\')
        if (p.length <= 2) {
            loadFiles("")
            return
        }
        val idx = p.lastIndexOf('\\')
        loadFiles(if (idx <= 2) p.substring(0, 2) + "\\" else p.substring(0, idx))
    }

    private fun downloadPcFile(entry: PcFsEntry) {
        val ip = pcIp
        val destFile = File(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PhoneSync"),
            entry.name
        )
        val startMs = System.currentTimeMillis()
        transferProgress = TransferProgressState("正在下载", entry.name, 0f, false, "准备中...")
        io.execute {
            val res = remoteClient.downloadFile(ip, entry.path, destFile) { done, total ->
                val sec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.05)
                val speed = String.format(Locale.US, "%.1f MB/s", (done / 1048576.0) / sec)
                val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                runOnUiThread {
                    transferProgress = TransferProgressState(
                        title = "正在下载",
                        fileName = entry.name,
                        progress = if (total > 0L) done.toFloat() / total.toFloat() else 0f,
                        indeterminate = total <= 0L,
                        detail = if (total > 0L) "$pct% · ${formatSize(done)} / ${formatSize(total)} · $speed" else "${formatSize(done)} · $speed"
                    )
                }
            }
            runOnUiThread {
                transferProgress = null
                res.onSuccess { bytes ->
                    val sec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.05)
                    toast("下载完成：${entry.name}（均速 ${String.format(Locale.US, "%.1f MB/s", (bytes / 1048576.0) / sec)}）")
                }.onFailure { toast("下载失败：${it.message}") }
            }
        }
    }

    private fun uploadUriToCurrentDir(uri: Uri) {
        val ip = pcIp
        val targetDir = currentPath
        if (ip.isEmpty() || targetDir.isEmpty()) return
        var fileName = "upload_${System.currentTimeMillis()}"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { fileName = it }
            }
        }
        val startMs = System.currentTimeMillis()
        transferProgress = TransferProgressState("正在上传", fileName, 0f, true, "准备中...")
        io.execute {
            val temp = File(cacheDir, fileName)
            try {
                contentResolver.openInputStream(uri)?.use { ins -> temp.outputStream().use { out -> ins.copyTo(out) } }
                    ?: error("无法读取所选文件")
                val remotePath = if (targetDir.endsWith("\\")) "$targetDir$fileName" else "$targetDir\\$fileName"
                val res = remoteClient.uploadFile(ip, remotePath, temp) { done, total ->
                    val sec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.05)
                    val speed = String.format(Locale.US, "%.1f MB/s", (done / 1048576.0) / sec)
                    val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                    runOnUiThread {
                        transferProgress = TransferProgressState(
                            title = "正在上传",
                            fileName = fileName,
                            progress = if (total > 0L) done.toFloat() / total.toFloat() else 0f,
                            indeterminate = total <= 0L,
                            detail = "$pct% · ${formatSize(done)} / ${formatSize(total)} · $speed"
                        )
                    }
                }
                runOnUiThread {
                    transferProgress = null
                    res.onSuccess { bytes ->
                        val sec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.05)
                        toast("上传完成：$fileName（均速 ${String.format(Locale.US, "%.1f MB/s", (bytes / 1048576.0) / sec)}）")
                        loadFiles(targetDir)
                    }.onFailure { toast("上传失败：${it.message}") }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    transferProgress = null
                    toast("上传异常：${t.message}")
                }
            } finally {
                temp.delete()
            }
        }
    }

    private fun mkdirOnPc(name: String) {
        val ip = pcIp
        if (ip.isEmpty() || currentPath.isEmpty()) return
        val remotePath = if (currentPath.endsWith("\\")) "$currentPath$name" else "$currentPath\\$name"
        io.execute {
            val res = remoteClient.mkdir(ip, remotePath)
            runOnUiThread {
                res.onSuccess {
                    toast("已创建：$name")
                    loadFiles(currentPath)
                }.onFailure { toast("创建失败：${it.message}") }
            }
        }
    }

    private fun discoverAndReconnect() {
        val gen = connectGeneration.incrementAndGet()
        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        val saved = prefs.getString("pc_ip", "").orEmpty().trim()
        toast("正在局域网寻找已配对电脑...")
        io.execute {
            val foundIp = LanDiscoveryClient.discoverPcIp(localIdentity.deviceId)
            val targetIp = foundIp ?: saved
            runOnUiThread {
                if (connectGeneration.get() != gen) return@runOnUiThread
                if (targetIp.isNotEmpty()) {
                    prefs.edit()
                        .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)
                        .remove(ConnectionStateStore.PREF_DISCONNECT_BY)
                        .apply {
                            if (foundIp != null && foundIp != saved) putString("pc_ip", foundIp)
                        }
                        .apply()
                    if (foundIp != null && foundIp != saved) {
                        pcIp = foundIp
                        remoteClient.resetClient()
                    }
                    startSyncService(targetIp, trigger = "manual")
                    toast(if (foundIp != null) "已发现电脑：$foundIp，正在连接..." else "正在重连 $targetIp...")
                } else {
                    toast("未发现电脑，请确认在同一 WiFi 或热点，或手动填写 IP")
                    showPairDialog = true
                }
            }
        }
    }

    private fun batchSync() {
        val pending = runCatching { clipStore.pendingCount() }.getOrDefault(0)
        if (pending == 0) {
            toast("离线剪贴板已全部同步")
            return
        }
        if (!isOnlineNow) {
            toast("有 $pending 条离线缓存，连上电脑后会自动补推")
            return
        }
        val intent = Intent(this, PhoneSyncService::class.java).apply {
            action = PhoneSyncService.ACTION_SYNC_BATCH
        }
        ContextCompat.startForegroundService(this, intent)
        toast("正在补推 $pending 条离线剪贴板...")
    }

    private fun pushCurrentClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = runCatching {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        }.getOrDefault("")
        if (text.isEmpty()) {
            toast("系统剪贴板为空（Android 17 限制直接读取）")
            return
        }
        sendTextToService(text)
        toast(if (isOnlineNow) "已推送到电脑 (${text.length}字)" else "未连接电脑，已暂存本地")
    }

    private fun sendTextToService(text: String) {
        val svc = Intent(this, PhoneSyncService::class.java).apply {
            action = PhoneSyncService.ACTION_SEND_TEXT
            putExtra(PhoneSyncService.EXTRA_TEXT, text)
        }
        ContextCompat.startForegroundService(this, svc)
    }

    private fun doPair(ip: String, code: String, expectedFpPrefix: String = "", onDone: (() -> Unit)? = null) {
        if (ip.isEmpty() || code.length != 6) {
            toast("请填写电脑 IP 和 6 位配对码")
            return
        }
        connectGeneration.incrementAndGet()
        io.execute {
            val client = PhoneSyncClient(identityManager, localIdentity, ClipboardEchoGuard(), {})
            val res = client.pair(ip, code, "${Build.MANUFACTURER}-${Build.MODEL}", expectedFpPrefix)
            runOnUiThread {
                res.onSuccess { name ->
                    val cleanName = name.trim()
                    getSharedPreferences("phonesync", MODE_PRIVATE).edit()
                        .putString("pc_ip", ip)
                        .putString("pc_name", cleanName)
                        .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)
                        .remove(ConnectionStateStore.PREF_DISCONNECT_BY)
                        .apply()
                    pcIp = ip
                    pcName = cleanName
                    remoteClient.resetClient()
                    startSyncService(ip, trigger = "pair", resetTls = true)
                    toast("已与 ${cleanName.ifBlank { ip }} 建立 mTLS 双向信任")
                    onDone?.invoke()
                }.onFailure { err ->
                    toast("配对失败: ${err.message}")
                }
            }
        }
    }

    private fun doDisconnect() {
        connectGeneration.incrementAndGet()
        val savedIp = pcIp.ifBlank { getSharedPreferences("phonesync", MODE_PRIVATE).getString("pc_ip", "").orEmpty().trim() }
        getSharedPreferences("phonesync", MODE_PRIVATE).edit()
            .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, true)
            .putString(ConnectionStateStore.PREF_DISCONNECT_BY, ConnectionStateStore.DISCONNECT_BY_LOCAL)
            .apply()
        if (PhoneSyncService.isRunning) {
            val intent = Intent(this, PhoneSyncService::class.java).apply {
                action = PhoneSyncService.ACTION_DISCONNECT
            }
            try { startService(intent) } catch (_: Throwable) {}
        } else {
            DebugLog.log(this, "Conn", "disconnected manual")
            ConnectionStateStore.update(
                ConnectionSnapshot(
                    phase = if (savedIp.isNotEmpty()) ConnectionPhase.DISCONNECTED_MANUAL else ConnectionPhase.UNPAIRED,
                    pcIp = savedIp
                )
            )
            WidgetUpdater.updateAll(this)
        }
        toast("已断开连接，暂停自动重连")
    }

    private fun doReconnect() {
        val saved = pcIp.ifBlank { getSharedPreferences("phonesync", MODE_PRIVATE).getString("pc_ip", "").orEmpty().trim() }
        if (saved.isEmpty()) {
            showPairDialog = true
            return
        }
        val gen = connectGeneration.incrementAndGet()
        val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
        prefs.edit()
            .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)
            .remove(ConnectionStateStore.PREF_DISCONNECT_BY)
            .apply()
        // Immediate UI feedback before the foreground service processes ACTION_START.
        ConnectionStateStore.update(ConnectionSnapshot(phase = ConnectionPhase.CONNECTING, pcIp = saved))
        // 1. Connect straight to the known IP immediately (no waiting for UDP discovery).
        startSyncService(saved, trigger = "manual")
        toast("正在直连 $saved...")
        // 2. Quietly check in the background in case the PC's DHCP IP changed.
        io.execute {
            val foundIp = LanDiscoveryClient.discoverPcIp(localIdentity.deviceId)
            if (foundIp != null && foundIp != saved && connectGeneration.get() == gen) {
                runOnUiThread {
                    if (connectGeneration.get() != gen) return@runOnUiThread
                    prefs.edit().putString("pc_ip", foundIp).apply()
                    pcIp = foundIp
                    remoteClient.resetClient()
                    startSyncService(foundIp, trigger = "manual")
                    toast("检测到电脑新 IP：$foundIp，已自动切换")
                }
            }
        }
    }

    private fun doUnpair() {
        connectGeneration.incrementAndGet()
        identityManager.clearTrustedPcCert()
        getSharedPreferences("phonesync", MODE_PRIVATE).edit()
            .remove("pc_ip")
            .remove("pc_name")
            .putBoolean(ConnectionStateStore.PREF_MANUAL_DISCONNECT, false)
            .remove(ConnectionStateStore.PREF_DISCONNECT_BY)
            .apply()
        remoteClient.resetClient()
        stopService(Intent(this, PhoneSyncService::class.java))
        pcIp = ""
        pcName = ""
        pcWallpaperBitmap = null
        try { File(filesDir, "pc_wallpaper.jpg").delete() } catch (_: Throwable) {}
        ConnectionStateStore.update(ConnectionSnapshot(phase = ConnectionPhase.UNPAIRED, pcIp = ""))
        WidgetUpdater.updateAll(this)
        clipItems = emptyList()
        searchClipItems = null
        drives = emptyList()
        fsEntries = emptyList()
        currentPath = ""
        toast("已解除与电脑的配对")
    }

    private var lastPcNameFetchAt = 0L
    private var lastWallpaperSyncAt = 0L

    private fun syncWallpapersIfNeeded() {
        val ip = pcIp.trim()
        if (ip.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastWallpaperSyncAt < 30_000L) return
        lastWallpaperSyncAt = now
        io.execute {
            // 1. Pull PC desktop wallpaper thumbnail -> cache locally for instant display.
            remoteClient.fetchWallpaper(ip).onSuccess { bytes ->
                if (bytes.isNotEmpty()) {
                    val f = File(filesDir, "pc_wallpaper.jpg")
                    try { f.writeBytes(bytes) } catch (_: Throwable) {}
                    val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    if (bmp != null) {
                        runOnUiThread { pcWallpaperBitmap = bmp }
                    }
                }
            }

            // 2. Best-effort extract Android static wallpaper -> push thumbnail to PC.
            val phoneWpBytes = extractPhoneWallpaperThumb() ?: return@execute
            val hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(phoneWpBytes)
                .joinToString("") { "%02x".format(it) }
            val prefs = getSharedPreferences("phonesync", MODE_PRIVATE)
            if (hash == prefs.getString("last_phone_wp_hash", "")) return@execute
            remoteClient.uploadWallpaper(ip, phoneWpBytes).onSuccess { ok ->
                if (ok) prefs.edit().putString("last_phone_wp_hash", hash).apply()
            }
        }
    }

    private fun extractPhoneWallpaperThumb(): ByteArray? {
        return runCatching {
            val wm = android.app.WallpaperManager.getInstance(this)
            val drawable = wm.drawable ?: return null
            val rawW = drawable.intrinsicWidth.takeIf { it > 0 } ?: 720
            val rawH = drawable.intrinsicHeight.takeIf { it > 0 } ?: 1280
            val maxW = 240
            val scale = if (rawW > maxW) maxW.toFloat() / rawW else 1f
            val tw = (rawW * scale).toInt().coerceAtLeast(1)
            val th = (rawH * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            drawable.setBounds(0, 0, tw, th)
            drawable.draw(canvas)
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            bmp.recycle()
            out.toByteArray()
        }.getOrNull()
    }

    private fun refreshPcNameIfNeeded() {
        val ip = pcIp.trim()
        if (ip.isEmpty()) return
        val now = System.currentTimeMillis()
        if (pcName.isNotBlank() && now - lastPcNameFetchAt < 60_000L) return
        if (now - lastPcNameFetchAt < 5_000L) return
        lastPcNameFetchAt = now
        io.execute {
            remoteClient.fetchDeviceName(ip).onSuccess { name ->
                if (name.isNotBlank() && name != pcName) {
                    getSharedPreferences("phonesync", MODE_PRIVATE).edit()
                        .putString("pc_name", name)
                        .apply()
                    runOnUiThread { pcName = name }
                }
            }
        }
    }

    private fun startSyncService(ip: String, trigger: String = "manual", resetTls: Boolean = false) {
        val intent = Intent(this, PhoneSyncService::class.java).apply {
            action = PhoneSyncService.ACTION_START
            putExtra(PhoneSyncService.EXTRA_PC_IP, ip)
            putExtra(PhoneSyncService.EXTRA_TRIGGER, trigger)
            if (resetTls) putExtra(PhoneSyncService.EXTRA_RESET_TLS, true)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                perms += Manifest.permission.POST_NOTIFICATIONS
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                perms += Manifest.permission.READ_MEDIA_IMAGES
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                perms += Manifest.permission.READ_MEDIA_VIDEO
            }
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 100)
        } else {
            toast("所需权限已全部授权")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
