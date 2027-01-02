package com.hx.phonesync.compose

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hx.phonesync.R
import com.hx.phonesync.sync.ConnectionPhase
import com.hx.phonesync.sync.ConnectionSnapshot
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun HomeScreen(
    enableBlur: Boolean,
    bottomInnerPadding: Dp,
    connState: ConnectionSnapshot,
    pcIp: String,
    pcName: String,
    pcWallpaper: Bitmap?,
    cacheCount: Int,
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
    onOpenFiles: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val colors = MiuixTheme.colorScheme
    val onlineColor = Color(0xFF34C759)
    val pausedColor = Color(0xFFFF9F0A)
    val revokedColor = Color(0xFFFF3B30)
    val effectiveIp = connState.pcIp.ifBlank { pcIp }
    val paired = effectiveIp.isNotEmpty() && connState.phase != ConnectionPhase.UNPAIRED
    val online = connState.isOnline

    val heroTint = when (connState.phase) {
        ConnectionPhase.CONNECTED -> onlineColor
        ConnectionPhase.CONNECTING -> colors.primary
        ConnectionPhase.RECONNECTING,
        ConnectionPhase.DISCONNECTED_MANUAL,
        ConnectionPhase.DISCONNECTED_BY_PEER -> pausedColor
        ConnectionPhase.REVOKED -> revokedColor
        ConnectionPhase.RETRY_PAUSED,
        ConnectionPhase.UNPAIRED -> colors.onSurfaceVariantSummary
    }
    val heroIcon = when (connState.phase) {
        ConnectionPhase.CONNECTED -> Icons.Rounded.CheckCircle
        ConnectionPhase.DISCONNECTED_MANUAL,
        ConnectionPhase.DISCONNECTED_BY_PEER -> Icons.Rounded.PauseCircle
        ConnectionPhase.UNPAIRED -> Icons.Rounded.QrCodeScanner
        else -> Icons.Rounded.CloudOff
    }
    val heroTitle = when {
        paired -> pcName.ifBlank { effectiveIp }
        else -> "等待配对"
    }
    val heroSubtitle = if (paired || connState.phase == ConnectionPhase.UNPAIRED) {
        connState.copy(pcIp = effectiveIp).homeSubtitle()
    } else {
        "扫码即可与 Windows 11 建立双向信任"
    }

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "咫尺",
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
                    .padding(horizontal = 12.dp),
                contentPadding = innerPadding,
                overscrollEffect = null
            ) {
                item {
                    Column(
                        modifier = Modifier.padding(top = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Unified status & paired-device card (clean native icon + crisp typography)
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (paired) {
                                        MiuixIconBadge(
                                            icon = Icons.Rounded.Computer,
                                            tint = heroTint,
                                            size = 44
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(CircleShape)
                                                .background(heroTint.copy(alpha = 0.14f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = heroIcon,
                                                contentDescription = null,
                                                tint = heroTint,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(14.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = heroTitle,
                                            fontSize = 18.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (paired) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(6.dp)
                                                        .clip(CircleShape)
                                                        .background(heroTint)
                                                )
                                                Spacer(Modifier.width(6.dp))
                                            }
                                            Text(
                                                text = heroSubtitle,
                                                fontSize = 13.sp,
                                                color = colors.onSurfaceVariantSummary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    if (paired) {
                                        TextButton(
                                            text = "吊销",
                                            onClick = onUnpair,
                                            insideMargin = androidx.compose.foundation.layout.PaddingValues(
                                                horizontal = 12.dp,
                                                vertical = 6.dp
                                            )
                                        )
                                    }
                                }

                                when (connState.phase) {
                                    ConnectionPhase.CONNECTED -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "推送剪贴板",
                                            onClick = onPushNow,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1.3f)
                                        )
                                        TextButton(
                                            text = "断开",
                                            onClick = onDisconnect,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    ConnectionPhase.CONNECTING -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "正在连接...",
                                            onClick = {},
                                            enabled = false,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1.3f)
                                        )
                                        TextButton(
                                            text = "断开",
                                            onClick = onDisconnect,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    ConnectionPhase.RECONNECTING -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "立即重连",
                                            onClick = onReconnect,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1.3f)
                                        )
                                        TextButton(
                                            text = "断开",
                                            onClick = onDisconnect,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    ConnectionPhase.DISCONNECTED_MANUAL,
                                    ConnectionPhase.DISCONNECTED_BY_PEER -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "重新连接",
                                            onClick = onReconnect,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1.3f)
                                        )
                                        TextButton(
                                            text = "暂存剪贴板",
                                            onClick = onPushNow,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    ConnectionPhase.REVOKED -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "重新扫码配对",
                                            onClick = onScanQr,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1.4f)
                                        )
                                        TextButton(
                                            text = "手动输入",
                                            onClick = onOpenPairDialog,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    ConnectionPhase.RETRY_PAUSED -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "立即重连",
                                            onClick = onReconnect,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1.3f)
                                        )
                                        TextButton(
                                            text = "暂存剪贴板",
                                            onClick = onPushNow,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    ConnectionPhase.UNPAIRED -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "扫码配对电脑",
                                            onClick = onScanQr,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1.4f)
                                        )
                                        TextButton(
                                            text = "手动输入",
                                            onClick = onOpenPairDialog,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }

                        // Quick overview card
                        Card(modifier = Modifier.fillMaxWidth()) {
                            ArrowPreference(
                                title = "自动剪贴板",
                                endActions = {
                                    Text(
                                        text = when {
                                            a11yEnabled && a11yReady && overlayReady -> "无障碍已启用"
                                            a11yEnabled -> "待授权"
                                            else -> "仅手动"
                                        },
                                        fontSize = 13.sp,
                                        color = colors.onSurfaceVariantSummary
                                    )
                                },
                                onClick = onOpenSettings
                            )
                            ArrowPreference(
                                title = "离线缓存",
                                summary = if (cacheCount > 0) "点击按 SHA-256 去重推送到电脑" else null,
                                endActions = {
                                    Text(
                                        text = "$cacheCount 条",
                                        fontSize = 13.sp,
                                        color = colors.onSurfaceVariantSummary
                                    )
                                },
                                onClick = onBatchSync
                            )
                            ArrowPreference(
                                title = "电脑文件",
                                endActions = {
                                    Text(
                                        text = if (online) "可浏览" else "离线",
                                        fontSize = 13.sp,
                                        color = colors.onSurfaceVariantSummary
                                    )
                                },
                                onClick = onOpenFiles
                            )
                        }

                        Spacer(Modifier.height(bottomInnerPadding))
                    }
                }
            }
        }
    }
}
