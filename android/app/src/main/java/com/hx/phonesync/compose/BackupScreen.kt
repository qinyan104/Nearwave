package com.hx.phonesync.compose

import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hx.phonesync.media.LocalAlbum
import com.hx.phonesync.media.MediaAlbumScanner
import com.hx.phonesync.security.DeviceIdentityManager
import com.hx.phonesync.sync.BackupSyncEvents
import com.hx.phonesync.sync.PcBackupConfig
import com.hx.phonesync.sync.PcBackupStatus
import com.hx.phonesync.sync.PcRemoteClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog
import java.io.File

private data class LocalFolderItem(
    val name: String,
    val relPath: String,
    val childDirCount: Int,
    val fileCount: Int
)

/**
 * Settings sub-page: real local album picker + incremental lossless backup to PC (Way B exact layout).
 * Uses true LazyColumn virtualization for albums and keeps all crypto/MediaStore I/O off the main thread
 * so slide-in navigation and scrolling stay locked at 120fps even with 60+ local albums.
 */
@Composable
fun BackupScreen(
    enableBlur: Boolean,
    isDark: Boolean,
    online: Boolean,
    pcIp: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = colors.surface)
    } else null
    val scope = rememberCoroutineScope()

    val cachedInitial = remember { MediaAlbumScanner.peekCached() }
    var albums by remember { mutableStateOf(cachedInitial ?: emptyList()) }
    var albumsLoading by remember { mutableStateOf(cachedInitial == null) }
    var remoteClient by remember { mutableStateOf<PcRemoteClient?>(null) }
    var pcConfig by remember { mutableStateOf<PcBackupConfig?>(null) }
    var pcStatus by remember { mutableStateOf<PcBackupStatus?>(null) }
    var busyAction by remember { mutableStateOf(false) }
    var showFolderPicker by remember { mutableStateOf(false) }
    var pickerRelPath by remember { mutableStateOf("") }
    var pickerFolders by remember { mutableStateOf<List<LocalFolderItem>>(emptyList()) }
    var pickerLoading by remember { mutableStateOf(false) }

    suspend fun refreshPcState(rc: PcRemoteClient? = remoteClient) {
        val client = rc ?: return
        if (!online || pcIp.isBlank()) return
        withContext(Dispatchers.IO) {
            client.fetchBackupConfig(pcIp).onSuccess { pcConfig = it }
            client.fetchBackupStatus(pcIp).onSuccess { pcStatus = it }
        }
    }

    // Initialize mTLS client and scan MediaStore strictly off the main thread so page slide-in never janks.
    LaunchedEffect(Unit) {
        val client = withContext(Dispatchers.IO) {
            runCatching {
                val idMgr = DeviceIdentityManager(context.applicationContext)
                PcRemoteClient(idMgr, idMgr.ensureLocalIdentity())
            }.getOrNull()
        }
        remoteClient = client
        refreshPcState(client)

        if (cachedInitial == null) {
            // Let the 220ms HyperOS slide-in animation finish cleanly before running a cold MediaStore scan.
            delay(180L)
        }
        val scanned = withContext(Dispatchers.IO) {
            MediaAlbumScanner.scan(context.applicationContext)
        }
        albums = scanned
        albumsLoading = false
    }

    // Real-time PC -> Phone sync: fetch immediately whenever online/client becomes ready, then listen for WS hints.
    LaunchedEffect(online, pcIp, remoteClient) {
        val rc = remoteClient ?: return@LaunchedEffect
        if (!online || pcIp.isBlank()) return@LaunchedEffect
        refreshPcState(rc)
        BackupSyncEvents.events.collect {
            refreshPcState(rc)
        }
    }

    // Load visible subdirectories inside /sdcard/<pickerRelPath> whenever visual folder picker opens or navigates.
    LaunchedEffect(showFolderPicker, pickerRelPath) {
        if (!showFolderPicker) return@LaunchedEffect
        pickerLoading = true
        val items = withContext(Dispatchers.IO) {
            val root = Environment.getExternalStorageDirectory()
            val dir = if (pickerRelPath.isEmpty()) root else File(root, pickerRelPath)
            val children = dir.listFiles() ?: emptyArray()
            children
                .filter { it.isDirectory && !it.name.startsWith(".") }
                .filterNot {
                    val rel = if (pickerRelPath.isEmpty()) it.name else "$pickerRelPath/${it.name}"
                    rel.equals("Android", ignoreCase = true) ||
                        rel.startsWith("Android/data", ignoreCase = true) ||
                        rel.startsWith("Android/obb", ignoreCase = true)
                }
                .map { sub ->
                    val rel = if (pickerRelPath.isEmpty()) sub.name else "$pickerRelPath/${sub.name}"
                    var dirs = 0
                    var files = 0
                    sub.listFiles()?.forEach { c ->
                        if (!c.name.startsWith(".")) {
                            if (c.isDirectory) dirs++ else files++
                        }
                    }
                    LocalFolderItem(sub.name, rel, dirs, files)
                }
                .sortedBy { it.name.lowercase() }
        }
        pickerFolders = items
        pickerLoading = false
    }

    // Smooth 500ms progress polling while a backup run is active on PC.
    LaunchedEffect(online, pcIp, remoteClient, pcStatus?.isRunning) {
        val rc = remoteClient ?: return@LaunchedEffect
        while (online && pcIp.isNotBlank() && pcStatus?.isRunning == true) {
            delay(500L)
            withContext(Dispatchers.IO) {
                rc.fetchBackupStatus(pcIp).onSuccess { pcStatus = it }
            }
        }
    }

    fun persistConfig(nextPaths: List<String>? = null, nextAuto: Boolean? = null) {
        val rc = remoteClient ?: return
        if (!online || pcIp.isBlank()) {
            Toast.makeText(context, "请先连接电脑后再修改备份配置", Toast.LENGTH_SHORT).show()
            return
        }
        val prev = pcConfig
        if (prev == null) {
            Toast.makeText(context, "正在同步电脑端配置，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        pcConfig = prev.copy(
            selectedPaths = nextPaths ?: prev.selectedPaths,
            autoOnConnect = nextAuto ?: prev.autoOnConnect
        )
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                rc.updateBackupConfig(pcIp, selectedPaths = nextPaths, autoOnConnect = nextAuto)
            }
            res.onSuccess { pcConfig = it }
                .onFailure {
                    pcConfig = prev
                    Toast.makeText(context, "保存失败：${it.message}", Toast.LENGTH_SHORT).show()
                }
        }
    }

    val configReady = pcConfig != null
    val selectedPaths = pcConfig?.selectedPaths ?: emptyList()
    val selectedLowerSet = remember(selectedPaths) { selectedPaths.map { it.lowercase() }.toSet() }
    val autoOnConnect = pcConfig?.autoOnConnect ?: false
    val running = pcStatus?.isRunning == true

    val dotColor = when {
        running -> NearwavePalette.info(isDark)
        pcStatus?.state == "error" -> NearwavePalette.danger(isDark)
        pcStatus?.state == "completed" -> NearwavePalette.online(isDark)
        online -> NearwavePalette.online(isDark)
        else -> colors.onSurfaceVariantSummary
    }

    val customPaths = remember(albums, selectedPaths) {
        val known = albums.map { it.relPath.lowercase() }.toSet()
        selectedPaths.filter { it.lowercase() !in known }
    }

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "相册与文件增量备份",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Symbol(MiuixIcons.Symbol.Back, "返回", tint = colors.onSurface, modifier = Modifier.size(22.dp))
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        popupHost = {}
    ) { innerPadding ->
        Box(
            modifier = (if (backdrop != null) Modifier.fillMaxSize().layerBackdrop(backdrop) else Modifier.fillMaxSize())
                .background(colors.surface)
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxHeight()
                    .scrollEndHaptic()
                    .overScrollVertical(onOffsetChanged = { scrollBehavior.state.overscrollOffset = it })
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = 14.dp),
                contentPadding = innerPadding,
                overscrollEffect = null
            ) {
                // Hero Status & Trigger Card
                item(key = "hero") {
                    Spacer(Modifier.height(10.dp))
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                PulsingStatusDot(
                                    color = dotColor,
                                    pulsing = running,
                                    glow = online && !running,
                                    size = 9.dp
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    val headline = when {
                                        !online -> "电脑当前离线，连接后可一键增量备份"
                                        pcStatus?.state == "scanning" -> "正在扫描选中相册清单..."
                                        pcStatus?.state == "running" -> {
                                            val s = pcStatus!!
                                            "正在备份 ${s.copiedFiles} / ${s.totalFiles}"
                                        }
                                        pcStatus?.state == "error" -> "备份异常：${pcStatus?.error.orEmpty()}"
                                        !pcStatus?.lastSummary.isNullOrBlank() -> pcStatus!!.lastSummary
                                        !configReady -> "正在同步电脑端备份配置..."
                                        else -> "已选 ${selectedPaths.size} 个相册 · 原样目录无损归档"
                                    }
                                    Text(
                                        text = headline,
                                        fontSize = 15.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface
                                    )
                                    val sub = pcConfig?.targetDir?.takeIf { it.isNotBlank() }?.let {
                                        "电脑目标目录：$it"
                                    } ?: "单向增量归档（手机删除不影响电脑备份，电脑误删自动补拉）"
                                    Text(
                                        text = sub,
                                        fontSize = 12.sp,
                                        color = colors.onSurfaceVariantSummary
                                    )
                                }
                            }

                            if (running) {
                                val st = pcStatus!!
                                if (st.state == "scanning" || (st.totalBytes <= 0L && st.totalFiles <= 0)) {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                } else {
                                    val prog = if (st.totalBytes > 0L) {
                                        (st.copiedBytes.toFloat() / st.totalBytes.toFloat()).coerceIn(0f, 1f)
                                    } else {
                                        (st.copiedFiles.toFloat() / st.totalFiles.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                                    }
                                    LinearProgressIndicator(progress = prog, modifier = Modifier.fillMaxWidth())
                                }
                                val speedStr = if (st.speedBps > 0L) " · ${formatSize(st.speedBps)}/s" else ""
                                val skipStr = if (st.skippedFiles > 0) " · 跳过 ${st.skippedFiles}" else ""
                                Text(
                                    text = "${st.currentFile}$speedStr$skipStr",
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    color = colors.onSurfaceVariantSummary
                                )
                            }

                            TextButton(
                                text = when {
                                    busyAction -> "处理中..."
                                    running -> "取消备份"
                                    else -> "立即备份到电脑"
                                },
                                enabled = online && configReady && !busyAction,
                                onClick = {
                                    val rc = remoteClient ?: return@TextButton
                                    busyAction = true
                                    scope.launch {
                                        if (running) {
                                            withContext(Dispatchers.IO) { rc.cancelBackup(pcIp) }
                                        } else {
                                            val res = withContext(Dispatchers.IO) { rc.startBackup(pcIp) }
                                            res.onFailure {
                                                Toast.makeText(context, it.message ?: "无法启动备份", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                        refreshPcState(rc)
                                        busyAction = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.textButtonColorsPrimary()
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // Auto-backup preference
                item(key = "policy") {
                    SmallTitle(text = "备份策略")
                    Card(modifier = Modifier.fillMaxWidth()) {
                        SwitchPreference(
                            title = "连接电脑后自动增量备份",
                            summary = if (autoOnConnect) {
                                "已开启：每次连上电脑后自动拉取新增照片与视频"
                            } else {
                                "仅手动触发；开启后可在局域网连接时静默增量同步"
                            },
                            checked = autoOnConnect,
                            enabled = configReady,
                            onCheckedChange = { checked ->
                                persistConfig(nextAuto = checked)
                            }
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }

                // Albums section header
                item(key = "albums_header") {
                    SmallTitle(text = "选择要备份的本地相册（${albums.size} 个 · 保留原目录分类）")
                }

                if (albumsLoading) {
                    item(key = "albums_loading") {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "正在扫描手机本地相册...",
                                fontSize = 13.5.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                } else if (albums.isEmpty()) {
                    item(key = "albums_empty") {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "未扫描到相册，请确认已授予媒体/所有文件访问权限",
                                fontSize = 13.5.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                } else {
                    // Virtualized album rows styled as a seamless grouped MIUIX Card!
                    // Only the ~7 visible rows are composed at a time (120fps even with 60+ albums).
                    itemsIndexed(
                        items = albums,
                        key = { _, a -> a.relPath }
                    ) { index, album ->
                        val isFirst = index == 0
                        val isLast = index == albums.lastIndex
                        val shape = RoundedCornerShape(
                            topStart = if (isFirst) 16.dp else 0.dp,
                            topEnd = if (isFirst) 16.dp else 0.dp,
                            bottomStart = if (isLast) 16.dp else 0.dp,
                            bottomEnd = if (isLast) 16.dp else 0.dp
                        )
                        val isChecked = album.relPath.lowercase() in selectedLowerSet
                        val summary = remember(album) {
                            val countText = buildString {
                                if (album.photoCount > 0) append("${album.photoCount} 张")
                                if (album.videoCount > 0) {
                                    if (isNotEmpty()) append(" · ")
                                    append("${album.videoCount} 视频")
                                }
                            }
                            "${album.relPath} · $countText · ${formatSize(album.totalBytes)}"
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(colors.surfaceContainer)
                        ) {
                            SwitchPreference(
                                title = album.name,
                                summary = summary,
                                checked = isChecked,
                                enabled = configReady,
                                onCheckedChange = { checked ->
                                    val next = selectedPaths.filterNot { it.equals(album.relPath, ignoreCase = true) }.toMutableList()
                                    if (checked) next.add(album.relPath)
                                    persistConfig(nextPaths = next)
                                }
                            )
                            if (!isLast) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                }

                // Custom folder section
                item(key = "custom_folders") {
                    Spacer(Modifier.height(10.dp))
                    SmallTitle(text = "其他文件夹（音乐 / 文档 / 下载等任意目录）")
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            customPaths.forEach { path ->
                                SwitchPreference(
                                    title = path.substringAfterLast('/'),
                                    summary = "$path · 自定义目录（大小+修改时间增量比对）",
                                    checked = true,
                                    enabled = configReady,
                                    onCheckedChange = { checked ->
                                        if (!checked) {
                                            val next = selectedPaths.filterNot { it.equals(path, ignoreCase = true) }
                                            persistConfig(nextPaths = next)
                                        }
                                    }
                                )
                            }
                            ArrowPreference(
                                title = "浏览手机文件夹并添加",
                                summary = "可视化选取 Music、Documents、Download 等任意目录",
                                onClick = {
                                    pickerRelPath = ""
                                    showFolderPicker = true
                                }
                            )
                        }
                    }
                    Spacer(Modifier.height(28.dp))
                }
            }
        }
    }

    if (showFolderPicker) {
        WindowDialog(
            show = true,
            title = "选择要备份的文件夹",
            summary = if (pickerRelPath.isEmpty()) "内部存储 /（请点击进入任意子目录后确认）" else "内部存储 / $pickerRelPath",
            onDismissRequest = { showFolderPicker = false }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (pickerRelPath.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.surfaceVariant.copy(alpha = 0.55f))
                            .clickable {
                                pickerRelPath = pickerRelPath.substringBeforeLast('/', "")
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Symbol(MiuixIcons.Symbol.Back, "上一级", tint = colors.primary, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "返回上一级",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.primary
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 300.dp)
                ) {
                    when {
                        pickerLoading -> {
                            Text(
                                text = "正在读取目录...",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }
                        pickerFolders.isEmpty() -> {
                            Text(
                                text = "当前目录下没有子文件夹，可直接点击下方「选择当前目录」",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.align(Alignment.Center).padding(horizontal = 8.dp)
                            )
                        }
                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                items(pickerFolders, key = { it.relPath }) { folder ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable { pickerRelPath = folder.relPath }
                                            .padding(horizontal = 10.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Symbol(
                                            MiuixIcons.Symbol.Folder,
                                            folder.name,
                                            tint = colors.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = folder.name,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = colors.onSurface,
                                                maxLines = 1
                                            )
                                            val meta = buildString {
                                                if (folder.fileCount > 0) append("${folder.fileCount} 个文件")
                                                if (folder.childDirCount > 0) {
                                                    if (isNotEmpty()) append(" · ")
                                                    append("${folder.childDirCount} 个子目录")
                                                }
                                                if (isEmpty()) append("空目录")
                                            }
                                            Text(
                                                text = meta,
                                                fontSize = 11.5.sp,
                                                color = colors.onSurfaceVariantSummary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        text = "取消",
                        onClick = { showFolderPicker = false },
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        text = "选择当前目录",
                        enabled = pickerRelPath.isNotEmpty() && configReady,
                        onClick = {
                            val rel = MediaAlbumScanner.normalizeRelDir(pickerRelPath)
                            if (rel.isNotEmpty() && !rel.contains("..")) {
                                val next = selectedPaths.filterNot { it.equals(rel, ignoreCase = true) } + rel
                                persistConfig(nextPaths = next)
                                Toast.makeText(context, "已添加备份目录：$rel", Toast.LENGTH_SHORT).show()
                                showFolderPicker = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary()
                    )
                }
            }
        }
    }
}
