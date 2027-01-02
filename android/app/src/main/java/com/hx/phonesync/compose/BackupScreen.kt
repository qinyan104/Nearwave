package com.hx.phonesync.compose

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * Settings sub-page: real local album picker + incremental lossless backup to PC (Way B exact layout).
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

    var albums by remember { mutableStateOf<List<LocalAlbum>>(emptyList()) }
    var albumsLoading by remember { mutableStateOf(true) }
    var pcConfig by remember { mutableStateOf<PcBackupConfig?>(null) }
    var pcStatus by remember { mutableStateOf<PcBackupStatus?>(null) }
    var busyAction by remember { mutableStateOf(false) }
    var showAddCustom by remember { mutableStateOf(false) }
    val customPathState = rememberTextFieldState()

    val remoteClient = remember {
        runCatching {
            val idMgr = DeviceIdentityManager(context.applicationContext)
            PcRemoteClient(idMgr, idMgr.ensureLocalIdentity())
        }.getOrNull()
    }

    suspend fun refreshPcState() {
        val rc = remoteClient ?: return
        if (!online || pcIp.isBlank()) return
        withContext(Dispatchers.IO) {
            rc.fetchBackupConfig(pcIp).onSuccess { pcConfig = it }
            rc.fetchBackupStatus(pcIp).onSuccess { pcStatus = it }
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            albums = MediaAlbumScanner.scan(context.applicationContext)
        }
        albumsLoading = false
        refreshPcState()
    }

    // Real-time PC -> Phone sync: fetch immediately whenever online becomes true, then listen for WS hints.
    LaunchedEffect(online, pcIp) {
        if (!online || pcIp.isBlank()) return@LaunchedEffect
        refreshPcState()
        BackupSyncEvents.events.collect {
            refreshPcState()
        }
    }

    // Smooth 500ms progress polling while a backup run is active on PC.
    LaunchedEffect(online, pcIp, pcStatus?.isRunning) {
        while (online && pcIp.isNotBlank() && pcStatus?.isRunning == true) {
            delay(500L)
            val rc = remoteClient ?: break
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
        // Optimistically update local state so rapid multi-album tapping never drops clicks,
        // and send ONLY the changed field(s) to PC.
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
                title = "相册增量备份",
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
                overscrollEffect = null,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Hero Status & Trigger Card
                item {
                    Spacer(Modifier.height(4.dp))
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
                                enabled = online && !busyAction,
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
                                        refreshPcState()
                                        busyAction = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.textButtonColorsPrimary()
                            )
                        }
                    }
                }

                // Auto-backup preference
                item {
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
                            onCheckedChange = { checked ->
                                persistConfig(nextAuto = checked)
                            }
                        )
                    }
                }

                // Local albums checklist
                item {
                    SmallTitle(text = "选择要备份的本地相册（保留原目录分类）")
                    Card(modifier = Modifier.fillMaxWidth()) {
                        if (albumsLoading) {
                            Text(
                                text = "正在扫描手机本地相册...",
                                fontSize = 13.5.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.padding(16.dp)
                            )
                        } else if (albums.isEmpty()) {
                            Text(
                                text = "未扫描到相册，请确认已授予媒体/所有文件访问权限",
                                fontSize = 13.5.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.padding(16.dp)
                            )
                        } else {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                albums.forEach { album ->
                                    val isChecked = selectedPaths.any { it.equals(album.relPath, ignoreCase = true) }
                                    val countText = buildString {
                                        if (album.photoCount > 0) append("${album.photoCount} 张")
                                        if (album.videoCount > 0) {
                                            if (isNotEmpty()) append(" · ")
                                            append("${album.videoCount} 视频")
                                        }
                                    }
                                    SwitchPreference(
                                        title = album.name,
                                        summary = "${album.relPath} · $countText · ${formatSize(album.totalBytes)}",
                                        checked = isChecked,
                                        enabled = configReady,
                                        onCheckedChange = { checked ->
                                            val next = selectedPaths.filterNot { it.equals(album.relPath, ignoreCase = true) }.toMutableList()
                                            if (checked) next.add(album.relPath)
                                            persistConfig(nextPaths = next)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Custom folder section
                item {
                    SmallTitle(text = "自定义目录（非相册文件也可备份）")
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            customPaths.forEach { path ->
                                SwitchPreference(
                                    title = path,
                                    summary = "自定义 /sdcard/ 目录",
                                    checked = true,
                                    onCheckedChange = { checked ->
                                        if (!checked) {
                                            val next = selectedPaths.filterNot { it.equals(path, ignoreCase = true) }
                                            persistConfig(nextPaths = next)
                                        }
                                    }
                                )
                            }
                            ArrowPreference(
                                title = "添加自定义目录",
                                summary = "例如 Download/WeiXin、Documents/Notes",
                                onClick = {
                                    customPathState.clearText()
                                    showAddCustom = true
                                }
                            )
                        }
                    }
                }

                item { Spacer(Modifier.height(28.dp)) }
            }
        }
    }

    if (showAddCustom) {
        WindowDialog(
            show = true,
            title = "添加自定义备份目录",
            summary = "填写手机存储相对路径（不含 /sdcard/ 前缀）",
            onDismissRequest = { showAddCustom = false }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    state = customPathState,
                    label = "例如 Download/WeiXin",
                    lineLimits = TextFieldLineLimits.SingleLine
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        text = "取消",
                        onClick = { showAddCustom = false },
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        text = "添加",
                        onClick = {
                            val rel = MediaAlbumScanner.normalizeRelDir(customPathState.text.toString())
                            if (rel.isNotEmpty() && !rel.contains("..")) {
                                val next = selectedPaths.filterNot { it.equals(rel, ignoreCase = true) } + rel
                                persistConfig(nextPaths = next)
                                showAddCustom = false
                            } else {
                                Toast.makeText(context, "请输入有效的相对路径", Toast.LENGTH_SHORT).show()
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
