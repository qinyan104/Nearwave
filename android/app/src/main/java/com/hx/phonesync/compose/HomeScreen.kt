package com.hx.phonesync.compose

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hx.phonesync.sync.ConnectionPhase
import com.hx.phonesync.sync.ConnectionSnapshot
import com.hx.phonesync.sync.RemoteClipboardEntry
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.BackupData
import top.yukonga.miuix.kmp.icon.symbol.BrowsingHistory
import top.yukonga.miuix.kmp.icon.symbol.Clipboard
import top.yukonga.miuix.kmp.icon.symbol.Computer
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Disconnect
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.QrCode
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
fun HomeScreen(
    enableBlur: Boolean,
    isDark: Boolean,
    bottomInnerPadding: Dp,
    connState: ConnectionSnapshot,
    pcIp: String,
    pcName: String,
    pcWallpaper: Bitmap?,
    cacheCount: Int,
    recentClips: List<RemoteClipboardEntry>,
    a11yEnabled: Boolean,
    a11yReady: Boolean,
    overlayReady: Boolean,
    onPushNow: () -> Unit,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    onBatchSync: () -> Unit,
    onScanQr: () -> Unit,
    onOpenPairDialog: () -> Unit,
    onUnpair: () -> Unit,
    onOpenClipboard: () -> Unit,
    onQuickCopyClip: (RemoteClipboardEntry) -> Unit,
    onOpenFiles: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenConnLog: () -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val colors = MiuixTheme.colorScheme
    val effectiveIp = connState.pcIp.ifBlank { pcIp }
    val paired = effectiveIp.isNotEmpty() && connState.phase != ConnectionPhase.UNPAIRED
    val online = connState.isOnline
    var showDeviceActions by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current

    val onlineColor = NearwavePalette.online(isDark)
    val warningColor = NearwavePalette.warning(isDark)
    val dangerColor = NearwavePalette.danger(isDark)
    val infoColor = NearwavePalette.info(isDark)

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "咫尺",
                actions = {
                    IconButton(onClick = onScanQr) {
                        Symbol(
                            symbol = MiuixIcons.Symbol.Scan,
                            contentDescription = "扫码配对",
                            tint = colors.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        popupHost = {}
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.fillMaxSize().layerBackdrop(backdrop) else Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier
                    .focusRestorer()
                    .fillMaxHeight()
                    .scrollEndHaptic()
                    .overScrollVertical(onOffsetChanged = { scrollBehavior.state.overscrollOffset = it })
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = 14.dp),
                contentPadding = innerPadding,
                overscrollEffect = null,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    Spacer(Modifier.height(4.dp))
                    HyperConnectHeroCard(
                        connState = connState,
                        effectiveIp = effectiveIp,
                        paired = paired,
                        pcName = pcName,
                        pcWallpaper = pcWallpaper,
                        onPushNow = onPushNow,
                        onDisconnect = onDisconnect,
                        onReconnect = onReconnect,
                        onScanQr = onScanQr,
                        onOpenPairDialog = onOpenPairDialog,
                        onMoreClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showDeviceActions = true
                        }
                    )
                }

                // 2x2 Bento Quick Hub
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            QuickHubTile(
                                symbol = MiuixIcons.Symbol.Folder,
                                tint = if (online) colors.primary else colors.onSurfaceVariantSummary,
                                title = "电脑文件",
                                status = if (online) "可浏览磁盘" else "当前离线",
                                accentStatus = online,
                                onClick = onOpenFiles,
                                modifier = Modifier.weight(1f)
                            )
                            QuickHubTile(
                                symbol = MiuixIcons.Symbol.Clipboard,
                                tint = when {
                                    a11yEnabled && a11yReady && overlayReady -> onlineColor
                                    a11yEnabled -> warningColor
                                    else -> colors.onSurfaceVariantSummary
                                },
                                title = "自动剪贴板",
                                status = when {
                                    a11yEnabled && a11yReady && overlayReady -> "无障碍已启用"
                                    a11yEnabled -> "待授予权限"
                                    else -> "仅手动推送"
                                },
                                accentStatus = a11yEnabled && a11yReady && overlayReady,
                                onClick = onOpenSettings,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            QuickHubTile(
                                symbol = MiuixIcons.Symbol.BackupData,
                                tint = if (cacheCount > 0) warningColor else onlineColor,
                                title = "离线缓存",
                                status = if (cacheCount > 0) "$cacheCount 条待补推" else "已全部同步",
                                accentStatus = cacheCount > 0,
                                onClick = onBatchSync,
                                modifier = Modifier.weight(1f)
                            )
                            QuickHubTile(
                                symbol = MiuixIcons.Symbol.BrowsingHistory,
                                tint = infoColor,
                                title = "连接记录",
                                status = when (connState.phase) {
                                    ConnectionPhase.CONNECTED -> "链路正常"
                                    ConnectionPhase.RECONNECTING -> "重连追踪中"
                                    ConnectionPhase.DISCONNECTED_MANUAL,
                                    ConnectionPhase.DISCONNECTED_BY_PEER -> "已主动断开"
                                    ConnectionPhase.REVOKED -> "证书异常"
                                    else -> "查看历史"
                                },
                                accentStatus = false,
                                onClick = onOpenConnLog,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // Recent Clipboard Preview
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SectionHeaderRow(
                            title = "最近剪贴板",
                            actionLabel = "全部",
                            onAction = onOpenClipboard
                        )
                        val previewItems = recentClips.take(3)
                        Card(modifier = Modifier.fillMaxWidth()) {
                            if (previewItems.isEmpty()) {
                                EmptyStateBlock(
                                    symbol = MiuixIcons.Symbol.Clipboard,
                                    title = "暂无剪贴板记录",
                                    subtitle = if (online) "在手机或电脑复制内容后将自动出现在这里" else "连接电脑后即可跨端同步历史记录"
                                )
                            } else {
                                Column(Modifier.fillMaxWidth()) {
                                    previewItems.forEachIndexed { idx, entry ->
                                        RecentClipRow(
                                            entry = entry,
                                            isDark = isDark,
                                            onTapCopy = { onQuickCopyClip(entry) }
                                        )
                                        if (idx < previewItems.lastIndex) {
                                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    Spacer(Modifier.height(bottomInnerPadding))
                }
            }
        }
    }

    // Device actions dialog (WindowDialog renders cleanly above bottom nav & handles system Back)
    WindowDialog(
        show = showDeviceActions,
        title = pcName.ifBlank { effectiveIp.ifBlank { "设备管理" } },
        summary = if (effectiveIp.isNotEmpty()) "已配对电脑 · $effectiveIp" else null,
        onDismissRequest = { showDeviceActions = false }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ArrowPreference(
                title = "修改电脑 IP / 重新配对",
                summary = "手动填写 IP 或重新扫码绑定",
                onClick = {
                    showDeviceActions = false
                    onOpenPairDialog()
                }
            )
            ArrowPreference(
                title = "查看连接记录",
                summary = "查看最近断开、重连与心跳追踪",
                onClick = {
                    showDeviceActions = false
                    onOpenConnLog()
                }
            )
            if (paired) {
                ArrowPreference(
                    title = "解除配对（吊销信任）",
                    summary = "清除本地电脑证书并停止同步",
                    onClick = {
                        showDeviceActions = false
                        onUnpair()
                    }
                )
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                text = "取消",
                onClick = { showDeviceActions = false },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun HyperConnectHeroCard(
    connState: ConnectionSnapshot,
    effectiveIp: String,
    paired: Boolean,
    pcName: String,
    pcWallpaper: Bitmap?,
    onPushNow: () -> Unit,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    onScanQr: () -> Unit,
    onOpenPairDialog: () -> Unit,
    onMoreClick: () -> Unit
) {
    val online = connState.isOnline
    val statusDotColor = when (connState.phase) {
        ConnectionPhase.CONNECTED -> Color(0xFF4ADE80)
        ConnectionPhase.CONNECTING -> Color(0xFF60A5FA)
        ConnectionPhase.RECONNECTING,
        ConnectionPhase.DISCONNECTED_MANUAL,
        ConnectionPhase.DISCONNECTED_BY_PEER -> Color(0xFFFBBF24)
        ConnectionPhase.REVOKED -> Color(0xFFF87171)
        ConnectionPhase.RETRY_PAUSED,
        ConnectionPhase.UNPAIRED -> Color(0xFF94A3B8)
    }

    val statusPillLabel = when (connState.phase) {
        ConnectionPhase.CONNECTED -> "已连接 · mTLS 1.3"
        ConnectionPhase.CONNECTING -> "正在建立加密通道..."
        ConnectionPhase.RECONNECTING -> {
            val delayPart = if (connState.nextRetryDelaySec > 0) " · ${connState.nextRetryDelaySec}s" else ""
            "自动重连 (${connState.retryAttempt}/${connState.maxRetries})$delayPart"
        }
        ConnectionPhase.RETRY_PAUSED -> "未连接 · 已暂停重连"
        ConnectionPhase.DISCONNECTED_MANUAL -> "已手动断开"
        ConnectionPhase.DISCONNECTED_BY_PEER -> "电脑端已断开"
        ConnectionPhase.REVOKED -> "证书已被电脑吊销"
        ConnectionPhase.UNPAIRED -> "等待首次配对"
    }

    val fallbackBrush = when (connState.phase) {
        ConnectionPhase.CONNECTED -> Brush.linearGradient(
            listOf(Color(0xFF173A63), Color(0xFF1C2D4B), Color(0xFF132033))
        )
        ConnectionPhase.CONNECTING -> Brush.linearGradient(
            listOf(Color(0xFF1E3A5F), Color(0xFF1E293B), Color(0xFF0F172A))
        )
        ConnectionPhase.DISCONNECTED_MANUAL,
        ConnectionPhase.DISCONNECTED_BY_PEER,
        ConnectionPhase.RECONNECTING -> Brush.linearGradient(
            listOf(Color(0xFF342C24), Color(0xFF23252C), Color(0xFF16181D))
        )
        ConnectionPhase.REVOKED -> Brush.linearGradient(
            listOf(Color(0xFF472126), Color(0xFF271B20), Color(0xFF171316))
        )
        else -> Brush.linearGradient(
            listOf(Color(0xFF272D38), Color(0xFF1C212A), Color(0xFF13171E))
        )
    }

    val scrimBrush = if (online) {
        Brush.verticalGradient(
            0f to Color(0x520B1324),
            0.55f to Color(0x990D1628),
            1f to Color(0xDE0A111F)
        )
    } else {
        Brush.verticalGradient(
            0f to Color(0x8814171F),
            0.55f to Color(0xC214171F),
            1f to Color(0xEE10131A)
        )
    }

    val grayscaleFilter = remember {
        ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.18f) })
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .squircleClip(24.dp)
            .background(fallbackBrush)
            .squircleBorder(
                width = 1.dp,
                color = Color.White.copy(alpha = if (online) 0.18f else 0.10f),
                cornerRadius = 24.dp
            )
    ) {
        // Frosted live PC desktop wallpaper backdrop (Direction B signature!)
        if (paired && pcWallpaper != null) {
            Image(
                bitmap = pcWallpaper.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                colorFilter = if (online) null else grayscaleFilter,
                modifier = Modifier
                    .matchParentSize()
                    .blur(if (online) 6.dp else 14.dp)
                    .alpha(if (online) 0.88f else 0.50f)
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(scrimBrush)
            )
        } else {
            // Subtle top-right ambient radial light for depth without wallpaper
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                statusDotColor.copy(alpha = if (online) 0.20f else 0.10f),
                                Color.Transparent
                            ),
                            radius = 650f
                        )
                    )
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header: Device badge + Name + Status pill + More button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .squircleClip(14.dp)
                        .background(Color.White.copy(alpha = if (online) 0.18f else 0.12f))
                        .squircleBorder(
                            0.75.dp,
                            Color.White.copy(alpha = 0.20f),
                            14.dp
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Symbol(
                        symbol = if (paired) MiuixIcons.Symbol.Computer else MiuixIcons.Symbol.QrCode,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Spacer(Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = if (paired) pcName.ifBlank { effectiveIp } else "配对你的 Windows 电脑",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    // Status capsule pill
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.28f))
                            .border(0.5.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                            .padding(start = 6.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        PulsingStatusDot(
                            color = statusDotColor,
                            pulsing = connState.isConnectingOrReconnecting,
                            glow = online,
                            size = 6.dp
                        )
                        Text(
                            text = statusPillLabel,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White.copy(alpha = 0.92f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (paired) {
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f))
                            .border(0.5.dp, Color.White.copy(alpha = 0.18f), CircleShape)
                            .clickable(onClick = onMoreClick),
                        contentAlignment = Alignment.Center
                    ) {
                        Symbol(
                            symbol = MiuixIcons.Symbol.More,
                            contentDescription = "设备管理",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // Subtle endpoint meta strip
            Text(
                text = if (paired) {
                    "$effectiveIp · 局域网端到端加密"
                } else {
                    "打开电脑端咫尺托盘面板，扫描二维码即刻建立双向信任"
                },
                fontSize = 12.sp,
                fontFamily = if (paired) FontFamily.Monospace else FontFamily.Default,
                color = Color.White.copy(alpha = 0.68f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            // Primary / Secondary Frosted Action Buttons
            when (connState.phase) {
                ConnectionPhase.CONNECTED -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HeroPillButton(
                        label = "推送剪贴板",
                        symbol = MiuixIcons.Symbol.Send,
                        emphasized = true,
                        onClick = onPushNow,
                        modifier = Modifier.weight(1.35f)
                    )
                    HeroPillButton(
                        label = "断开",
                        symbol = MiuixIcons.Symbol.Disconnect,
                        emphasized = false,
                        onClick = onDisconnect,
                        modifier = Modifier.weight(1f)
                    )
                }
                ConnectionPhase.CONNECTING -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HeroPillButton(
                        label = "正在连接...",
                        symbol = MiuixIcons.Symbol.Refresh,
                        emphasized = true,
                        enabled = false,
                        onClick = {},
                        modifier = Modifier.weight(1.35f)
                    )
                    HeroPillButton(
                        label = "取消",
                        symbol = MiuixIcons.Symbol.Disconnect,
                        emphasized = false,
                        onClick = onDisconnect,
                        modifier = Modifier.weight(1f)
                    )
                }
                ConnectionPhase.RECONNECTING -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HeroPillButton(
                        label = "立即重连",
                        symbol = MiuixIcons.Symbol.Refresh,
                        emphasized = true,
                        onClick = onReconnect,
                        modifier = Modifier.weight(1.35f)
                    )
                    HeroPillButton(
                        label = "断开",
                        symbol = MiuixIcons.Symbol.Disconnect,
                        emphasized = false,
                        onClick = onDisconnect,
                        modifier = Modifier.weight(1f)
                    )
                }
                ConnectionPhase.DISCONNECTED_MANUAL,
                ConnectionPhase.DISCONNECTED_BY_PEER -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HeroPillButton(
                        label = "重新连接",
                        symbol = MiuixIcons.Symbol.Link,
                        emphasized = true,
                        onClick = onReconnect,
                        modifier = Modifier.weight(1.35f)
                    )
                    HeroPillButton(
                        label = "暂存剪贴板",
                        symbol = MiuixIcons.Symbol.Clipboard,
                        emphasized = false,
                        onClick = onPushNow,
                        modifier = Modifier.weight(1f)
                    )
                }
                ConnectionPhase.RETRY_PAUSED -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HeroPillButton(
                        label = "立即重连",
                        symbol = MiuixIcons.Symbol.Refresh,
                        emphasized = true,
                        onClick = onReconnect,
                        modifier = Modifier.weight(1.35f)
                    )
                    HeroPillButton(
                        label = "暂存剪贴板",
                        symbol = MiuixIcons.Symbol.Clipboard,
                        emphasized = false,
                        onClick = onPushNow,
                        modifier = Modifier.weight(1f)
                    )
                }
                ConnectionPhase.REVOKED,
                ConnectionPhase.UNPAIRED -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HeroPillButton(
                        label = if (connState.phase == ConnectionPhase.REVOKED) "重新扫码配对" else "扫码配对电脑",
                        symbol = MiuixIcons.Symbol.Scan,
                        emphasized = true,
                        onClick = onScanQr,
                        modifier = Modifier.weight(1.4f)
                    )
                    HeroPillButton(
                        label = "手动输入",
                        symbol = MiuixIcons.Symbol.QrCode,
                        emphasized = false,
                        onClick = onOpenPairDialog,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroPillButton(
    label: String,
    symbol: VariableSymbol,
    emphasized: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val bg = when {
        !enabled -> Color.White.copy(alpha = 0.22f)
        emphasized -> Color.White.copy(alpha = 0.94f)
        else -> Color.White.copy(alpha = 0.16f)
    }
    val fg = when {
        !enabled -> Color.White.copy(alpha = 0.72f)
        emphasized -> Color(0xFF0F172A)
        else -> Color.White
    }
    Row(
        modifier = modifier
            .height(42.dp)
            .squircleClip(14.dp)
            .background(bg)
            .then(
                if (!emphasized) Modifier.squircleBorder(
                    0.75.dp,
                    Color.White.copy(alpha = 0.18f),
                    14.dp
                ) else Modifier
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Symbol(
            symbol = symbol,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(17.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun QuickHubTile(
    symbol: VariableSymbol,
    tint: Color,
    title: String,
    status: String,
    accentStatus: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiuixTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    Card(
        modifier = modifier,
        cornerRadius = 20.dp,
        pressFeedbackType = PressFeedbackType.Sink,
        showIndication = true,
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MiuixSymbolBadge(
                symbol = symbol,
                tint = tint,
                size = 36.dp
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = status,
                    fontSize = 12.sp,
                    fontWeight = if (accentStatus) FontWeight.Medium else FontWeight.Normal,
                    color = if (accentStatus) tint else colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun RecentClipRow(
    entry: RemoteClipboardEntry,
    isDark: Boolean,
    onTapCopy: () -> Unit
) {
    val colors = MiuixTheme.colorScheme
    val tagColor = if (entry.isPhone) NearwavePalette.phoneTag(isDark) else NearwavePalette.pcTag(isDark)
    val label = when {
        entry.mime.startsWith("image/", ignoreCase = true) -> "[图片] ${entry.text}"
        entry.mime.equals("file/ref", ignoreCase = true) -> "[文件] ${entry.text}"
        else -> entry.text.replace('\n', ' ')
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onTapCopy)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = label,
                fontSize = 14.sp,
                lineHeight = 19.sp,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(tagColor.copy(alpha = 0.13f))
                        .padding(horizontal = 7.dp, vertical = 1.5.dp)
                ) {
                    Text(
                        text = if (entry.isPhone) "手机" else "电脑",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = tagColor
                    )
                }
                if (entry.updatedAt > 0L) {
                    Text(
                        text = formatClipRelativeTime(entry.updatedAt),
                        fontSize = 11.5.sp,
                        color = colors.onSurfaceVariantSummary
                    )
                }
            }
        }
        val isImage = entry.mime.startsWith("image/", ignoreCase = true)
        Box(
            modifier = Modifier
                .size(34.dp)
                .squircleClip(10.dp)
                .background(colors.surfaceVariant)
                .clickable(onClick = onTapCopy),
            contentAlignment = Alignment.Center
        ) {
            Symbol(
                symbol = if (isImage) MiuixIcons.Symbol.Download else MiuixIcons.Symbol.Copy,
                contentDescription = if (isImage) "保存图片" else "复制",
                tint = colors.onSurface,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}
