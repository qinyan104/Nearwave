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
    online: Boolean,
    manualDisconnect: Boolean,
    pcIp: String,
    pcName: String,
    pcWallpaper: Bitmap?,
    statusText: String,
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
    val paired = pcIp.isNotEmpty()

    val heroTint = when {
        online -> onlineColor
        paired && manualDisconnect -> pausedColor
        else -> colors.onSurfaceVariantSummary
    }
    val heroIcon = when {
        online -> Icons.Rounded.CheckCircle
        paired && manualDisconnect -> Icons.Rounded.PauseCircle
        !paired -> Icons.Rounded.QrCodeScanner
        else -> Icons.Rounded.CloudOff
    }
    val heroTitle = when {
        paired -> pcName.ifBlank { pcIp }
        else -> "等待配对"
    }
    val heroSubtitle = when {
        online -> "在线 · $pcIp · mTLS 1.3"
        paired && manualDisconnect -> "已手动断开 · $pcIp"
        paired -> "未连接 · $pcIp"
        else -> "扫码即可与 Windows 11 建立双向信任"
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
                        // Unified status & paired-device card with PC wallpaper backdrop
                        val wpImageBitmap = remember(pcWallpaper) { pcWallpaper?.asImageBitmap() }
                        val scrimBase = colors.surfaceContainer
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                if (paired && wpImageBitmap != null) {
                                    Image(
                                        bitmap = wpImageBitmap,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        alpha = if (online) 0.85f else 0.35f,
                                        modifier = Modifier.matchParentSize()
                                    )
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .background(
                                                Brush.horizontalGradient(
                                                    colorStops = arrayOf(
                                                        0f to scrimBase.copy(alpha = 0.88f),
                                                        0.55f to scrimBase.copy(alpha = 0.62f),
                                                        1f to scrimBase.copy(alpha = 0.42f)
                                                    )
                                                )
                                            )
                                    )
                                }

                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (!paired) {
                                            Box(
                                                modifier = Modifier
                                                    .size(48.dp)
                                                    .clip(CircleShape)
                                                    .background(heroTint.copy(alpha = 0.14f)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = heroIcon,
                                                    contentDescription = null,
                                                    tint = heroTint,
                                                    modifier = Modifier.size(26.dp)
                                                )
                                            }
                                            Spacer(Modifier.width(14.dp))
                                        }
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
                                            Text(
                                                text = heroSubtitle,
                                                fontSize = 13.sp,
                                                color = colors.onSurface.copy(alpha = 0.78f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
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

                                    when {
                                        online -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                        paired && manualDisconnect -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                        paired -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                        else -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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

@Composable
private fun FrontLaptopDeviceFrame(
    wallpaper: Bitmap?,
    online: Boolean,
    statusColor: Color,
    dotBorderColor: Color
) {
    val imageBitmap = remember(wallpaper) { wallpaper?.asImageBitmap() }
    val fallbackBrush = remember {
        Brush.linearGradient(
            listOf(Color(0xFFD9EEFF), Color(0xFFF3F6FB), Color(0xFFE7E2FB))
        )
    }

    Box(
        modifier = Modifier
            .width(70.dp)
            .height(44.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.alpha(if (online) 1f else 0.72f)
        ) {
            // Wide 16:9-ish laptop lid (slim dark bezel, no extra outer ring)
            Box(
                modifier = Modifier
                    .width(56.dp)
                    .height(33.dp)
                    .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 1.dp, bottomEnd = 1.dp))
                    .background(Color(0xFF1C2026))
                    .padding(start = 2.dp, end = 2.dp, top = 2.5.dp, bottom = 2.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(1.5.dp))
                        .background(fallbackBrush)
                ) {
                    if (imageBitmap != null) {
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = "电脑壁纸",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                // Tiny webcam dot
                Box(
                    modifier = Modifier
                        .size(1.8.dp)
                        .align(Alignment.TopCenter)
                        .clip(CircleShape)
                        .background(Color(0xFF525862))
                )
            }
            // Clear wider laptop base / hinge deck so it reads unmistakably as a laptop, not a tablet
            Box(
                modifier = Modifier
                    .width(68.dp)
                    .height(5.dp)
                    .clip(RoundedCornerShape(bottomStart = 3.5.dp, bottomEnd = 3.5.dp, topStart = 0.5.dp, topEnd = 0.5.dp))
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xFFD5DBE3), Color(0xFF9EA7B3))
                        )
                    )
            ) {
                Box(
                    modifier = Modifier
                        .width(12.dp)
                        .height(1.8.dp)
                        .align(Alignment.TopCenter)
                        .clip(RoundedCornerShape(bottomStart = 1.dp, bottomEnd = 1.dp))
                        .background(Color(0xFF7B8491))
                )
            }
        }
    }
}
