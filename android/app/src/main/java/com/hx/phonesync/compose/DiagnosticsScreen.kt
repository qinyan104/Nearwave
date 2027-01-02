package com.hx.phonesync.compose

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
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
import com.hx.phonesync.sync.DiagReport
import com.hx.phonesync.sync.DiagStatus
import com.hx.phonesync.sync.NetworkDiagnostics
import kotlinx.coroutines.Dispatchers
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
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/** Settings sub-page: one-click local network & mTLS link diagnostics. */
@Composable
fun DiagnosticsScreen(
    enableBlur: Boolean,
    isDark: Boolean,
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

    var running by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<DiagReport?>(null) }

    fun runCheck() {
        if (running) return
        running = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                NetworkDiagnostics.run(context.applicationContext, pcIp)
            }
            report = res
            running = false
        }
    }

    LaunchedEffect(Unit) {
        runCheck()
    }

    val statusColor = when (report?.overall) {
        DiagStatus.OK -> NearwavePalette.online(isDark)
        DiagStatus.WARN -> NearwavePalette.warning(isDark)
        DiagStatus.ERROR -> NearwavePalette.danger(isDark)
        null -> NearwavePalette.info(isDark)
    }

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "网络一键体检",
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
                                    color = statusColor,
                                    pulsing = running,
                                    glow = report?.overall == DiagStatus.OK,
                                    size = 9.dp
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = when {
                                            running -> "正在全面体检局域网与 mTLS 链路..."
                                            report != null -> report!!.summary
                                            else -> "点击下方按钮开始体检"
                                        },
                                        fontSize = 15.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface
                                    )
                                    Text(
                                        text = report?.let { "耗时 ${it.durationMs} ms · 涵盖 Wi-Fi、VPN、保活与电脑端口检测" }
                                            ?: "检测 Wi-Fi 频段、VPN 干扰、本机服务与电脑端口可达性",
                                        fontSize = 12.sp,
                                        color = colors.onSurfaceVariantSummary
                                    )
                                }
                            }

                            if (running) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                TextButton(
                                    text = if (running) "检测中..." else "重新体检",
                                    onClick = { runCheck() },
                                    enabled = !running,
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.textButtonColorsPrimary()
                                )
                                if (report != null && !running) {
                                    TextButton(
                                        text = "复制报告",
                                        onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("NearwaveDiag", report!!.toPlainText()))
                                            Toast.makeText(context, "已复制体检报告", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }

                val current = report
                if (current != null) {
                    item {
                        SmallTitle(text = "检查明细（${current.checks.size} 项）")
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                current.checks.forEachIndexed { idx, chk ->
                                    val dotColor = when (chk.status) {
                                        DiagStatus.OK -> NearwavePalette.online(isDark)
                                        DiagStatus.WARN -> NearwavePalette.warning(isDark)
                                        DiagStatus.ERROR -> NearwavePalette.danger(isDark)
                                    }
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 13.dp),
                                        verticalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(dotColor)
                                            )
                                            Spacer(Modifier.width(10.dp))
                                            Text(
                                                text = chk.title,
                                                fontSize = 14.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.onSurface
                                            )
                                        }
                                        Text(
                                            text = chk.detail,
                                            fontSize = 13.sp,
                                            color = colors.onSurfaceVariantSummary,
                                            modifier = Modifier.padding(start = 18.dp)
                                        )
                                        if (chk.suggestion.isNotBlank()) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 18.dp, top = 2.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(dotColor.copy(alpha = 0.12f))
                                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                                            ) {
                                                Text(
                                                    text = "建议：${chk.suggestion}",
                                                    fontSize = 12.5.sp,
                                                    color = colors.onSurface
                                                )
                                            }
                                        }
                                    }
                                    if (idx < current.checks.lastIndex) {
                                        HorizontalDivider(modifier = Modifier.padding(start = 34.dp, end = 16.dp))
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
