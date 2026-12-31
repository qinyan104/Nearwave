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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * Exact structural copy of tiann/KernelSU HomeMiuix.kt:
 * Per-page Scaffold + MiuixScrollBehavior + GlassTopAppBar(progressiveBlur = true)
 * + layerBackdrop + overscrollEffect = null + contentPadding = innerPadding.
 */
@Composable
fun HomeScreen(
    enableBlur: Boolean,
    bottomInnerPadding: Dp,
    online: Boolean,
    pcIp: String,
    statusText: String,
    cacheCount: Int,
    xposedEnabled: Boolean,
    onPushNow: () -> Unit,
    onDiscoverReconnect: () -> Unit,
    onBatchSync: () -> Unit,
    onPair: (String, String) -> Unit,
    onOpenFiles: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val colors = MiuixTheme.colorScheme
    val onlineColor = Color(0xFF34C759)
    var ipField by remember(pcIp) { mutableStateOf(pcIp) }
    var codeField by remember { mutableStateOf("") }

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
                        // StatusCard
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(CircleShape)
                                            .background((if (online) onlineColor else colors.onSurfaceVariantSummary).copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = if (online) Icons.Rounded.CheckCircle else Icons.Rounded.CloudOff,
                                            contentDescription = null,
                                            tint = if (online) onlineColor else colors.onSurfaceVariantSummary,
                                            modifier = Modifier.size(26.dp)
                                        )
                                    }
                                    Spacer(Modifier.width(16.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = when {
                                                online -> "已连接"
                                                pcIp.isNotEmpty() -> "未连接"
                                                else -> "等待配对"
                                            },
                                            fontSize = 19.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = if (online && pcIp.isNotEmpty()) pcIp else statusText,
                                            fontSize = 13.sp,
                                            color = colors.onSurfaceVariantSummary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (online) {
                                    TextButton(
                                        text = "推送当前剪贴板",
                                        onClick = onPushNow,
                                        colors = ButtonDefaults.textButtonColorsPrimary(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        TextButton(
                                            text = "发现重连",
                                            onClick = onDiscoverReconnect,
                                            colors = ButtonDefaults.textButtonColorsPrimary(),
                                            modifier = Modifier.weight(1f)
                                        )
                                        TextButton(
                                            text = "暂存剪贴板",
                                            onClick = onPushNow,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }

                        if (!online) {
                            SmallTitle(text = if (pcIp.isEmpty()) "首次配对电脑" else "快速配对 / 更换 IP")
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    TextField(
                                        value = ipField,
                                        onValueChange = { ipField = it },
                                        label = "电脑 IP（如 192.168.43.100）",
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    TextField(
                                        value = codeField,
                                        onValueChange = { codeField = it.take(6) },
                                        label = "6 位一次性配对码",
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    TextButton(
                                        text = "建立 mTLS 双向信任",
                                        onClick = { onPair(ipField.trim(), codeField.trim()) },
                                        colors = ButtonDefaults.textButtonColorsPrimary(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }

                        // InfoCard (no redundant dividers — native miuix-preference rhythm)
                        Card(modifier = Modifier.fillMaxWidth()) {
                            ArrowPreference(
                                title = "无感同步",
                                endActions = {
                                    Text(
                                        text = if (xposedEnabled) "LSPosed" else "已暂停",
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
