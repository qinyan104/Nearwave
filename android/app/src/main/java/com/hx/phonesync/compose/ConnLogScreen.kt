package com.hx.phonesync.compose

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hx.phonesync.DebugLog
import com.hx.phonesync.sync.ConnLogFormat
import com.hx.phonesync.sync.ConnectionPhase
import com.hx.phonesync.sync.ConnectionStateStore
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.BrowsingHistory
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/** Settings sub-page: live connection timeline so silent drops and reconnects are effortless to trace. */
@Composable
fun ConnLogScreen(
    enableBlur: Boolean,
    isDark: Boolean,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = colors.surface)
    } else null
    val connState by ConnectionStateStore.state.collectAsState()
    val raw = remember(connState.updatedAtMs) { DebugLog.tail(context, "Conn", 80) }
    val summary = remember(raw) { ConnLogFormat.summary(raw) }
    val entries = remember(raw) { ConnLogFormat.entries(raw) }

    val statusColor = when (connState.phase) {
        ConnectionPhase.CONNECTED -> NearwavePalette.online(isDark)
        ConnectionPhase.CONNECTING -> NearwavePalette.info(isDark)
        ConnectionPhase.RECONNECTING,
        ConnectionPhase.DISCONNECTED_MANUAL,
        ConnectionPhase.DISCONNECTED_BY_PEER -> NearwavePalette.warning(isDark)
        ConnectionPhase.REVOKED -> NearwavePalette.danger(isDark)
        else -> colors.onSurfaceVariantSummary
    }

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "连接记录",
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
                item {
                    Spacer(Modifier.height(4.dp))
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            PulsingStatusDot(
                                color = statusColor,
                                pulsing = connState.isConnectingOrReconnecting,
                                glow = connState.isOnline,
                                size = 8.dp
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = summary ?: connState.homeSubtitle(),
                                    fontSize = 15.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface
                                )
                                Text(
                                    text = "实时追踪最近 80 条链路事件（自动滚动保留）",
                                    fontSize = 12.sp,
                                    color = colors.onSurfaceVariantSummary
                                )
                            }
                        }
                    }
                }

                item {
                    SmallTitle(text = "事件时间线")
                    Card(modifier = Modifier.fillMaxWidth()) {
                        if (entries.isEmpty()) {
                            EmptyStateBlock(
                                symbol = MiuixIcons.Symbol.BrowsingHistory,
                                title = "暂无连接记录",
                                subtitle = "连接、断开或网络切换事件会自动记录在这里"
                            )
                        } else {
                            Column(Modifier.fillMaxWidth()) {
                                entries.forEachIndexed { idx, e ->
                                    val dotColor = when {
                                        e.text.contains("已连接") -> NearwavePalette.online(isDark)
                                        e.text.contains("吊销") || e.text.contains("中断") -> NearwavePalette.danger(isDark)
                                        e.text.contains("断开") || e.text.contains("重试") || e.text.contains("暂停") -> NearwavePalette.warning(isDark)
                                        else -> NearwavePalette.info(isDark)
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(dotColor)
                                        )
                                        Spacer(Modifier.width(12.dp))
                                        Text(
                                            text = e.text,
                                            fontSize = 14.sp,
                                            color = colors.onSurface,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = e.time,
                                            fontSize = 12.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = colors.onSurfaceVariantSummary
                                        )
                                    }
                                    if (idx < entries.lastIndex) {
                                        HorizontalDivider(modifier = Modifier.padding(start = 35.dp, end = 16.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                item { Spacer(Modifier.height(28.dp)) }
            }
        }
    }
}
