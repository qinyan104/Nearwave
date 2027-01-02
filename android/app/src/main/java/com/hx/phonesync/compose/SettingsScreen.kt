package com.hx.phonesync.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * Grouped MIUIX Settings layout modeled after HyperOS System Settings:
 * clear SmallTitle sections with breathing room between Cards.
 */
@Composable
fun SettingsScreen(
    enableBlur: Boolean,
    bottomInnerPadding: Dp,
    pcIp: String,
    a11yEnabled: Boolean,
    a11yReady: Boolean,
    overlayReady: Boolean,
    catchupEnabled: Boolean,
    onToggleA11y: (Boolean) -> Unit,
    onToggleCatchup: (Boolean) -> Unit,
    onOpenA11ySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    colorMode: Int,
    onEditPcIp: () -> Unit,
    onUnpair: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenThemeSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    onWidgetHint: () -> Unit,
    onOpenConnLog: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenBackup: () -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val colors = MiuixTheme.colorScheme
    val modeLabel = when (colorMode) {
        1 -> "浅色"
        2 -> "深色"
        else -> "跟随系统"
    }

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "设置",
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
                overscrollEffect = null
            ) {
                item {
                    Column(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SmallTitle(text = "设备与连接")
                        Card(modifier = Modifier.fillMaxWidth()) {
                            ArrowPreference(
                                title = "电脑 IP 与重新配对",
                                summary = if (pcIp.isNotEmpty()) "当前：$pcIp" else "未配置电脑 IP",
                                onClick = onEditPcIp
                            )
                            ArrowPreference(
                                title = "相册与文件增量备份",
                                summary = "原样目录无损备份相册、音乐与文档，支持断点续传",
                                onClick = onOpenBackup
                            )
                            ArrowPreference(
                                title = "网络一键体检",
                                summary = "检测 Wi-Fi 频段、VPN 干扰、保活与电脑端口延迟",
                                onClick = onOpenDiagnostics
                            )
                            ArrowPreference(
                                title = "连接记录",
                                summary = "查看最近断开、重连与心跳追踪",
                                onClick = onOpenConnLog
                            )
                            if (pcIp.isNotEmpty()) {
                                ArrowPreference(
                                    title = "解除电脑配对",
                                    summary = "清除本地保存的 mTLS 电脑证书",
                                    onClick = onUnpair
                                )
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        SmallTitle(text = "剪贴板同步")
                        Card(modifier = Modifier.fillMaxWidth()) {
                            SwitchPreference(
                                title = "无障碍自动剪贴板（实验）",
                                summary = when {
                                    a11yEnabled && a11yReady && overlayReady -> "免 Root，检测到复制动作后透明窗自动同步"
                                    a11yEnabled && !a11yReady -> "请开启下方「无障碍服务」"
                                    a11yEnabled && !overlayReady -> "请开启下方「悬浮窗权限」"
                                    else -> "当前仅手动推送（磁贴 / 小组件 / 分享）"
                                },
                                checked = a11yEnabled,
                                onCheckedChange = onToggleA11y
                            )
                            if (a11yEnabled) {
                                SwitchPreference(
                                    title = "解锁补采",
                                    summary = if (catchupEnabled) {
                                        "解锁屏幕时补读一次剪贴板（内容未变不重复推送）"
                                    } else {
                                        "已关闭：仅依赖实时触发"
                                    },
                                    checked = catchupEnabled,
                                    onCheckedChange = onToggleCatchup
                                )
                            }
                            if (a11yEnabled && !a11yReady) {
                                ArrowPreference(
                                    title = "开启无障碍服务",
                                    summary = "在系统中打开「咫尺剪贴板自动同步」",
                                    onClick = onOpenA11ySettings
                                )
                            }
                            if (a11yEnabled && !overlayReady) {
                                ArrowPreference(
                                    title = "开启悬浮窗权限",
                                    summary = "允许后台拉起 0.05s 透明窗读取剪贴板（HyperOS 需同时开启后台弹出界面）",
                                    onClick = onOpenOverlaySettings
                                )
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        SmallTitle(text = "权限与快捷方式")
                        Card(modifier = Modifier.fillMaxWidth()) {
                            ArrowPreference(
                                title = "通知与媒体权限",
                                summary = "用于后台保活状态、快传进度与相册监听",
                                onClick = onRequestPermissions
                            )
                            ArrowPreference(
                                title = "桌面小组件",
                                summary = "长按桌面添加「咫尺」快捷推送卡片",
                                onClick = onWidgetHint
                            )
                        }

                        Spacer(Modifier.height(6.dp))
                        SmallTitle(text = "外观与关于")
                        Card(modifier = Modifier.fillMaxWidth()) {
                            ArrowPreference(
                                title = "主题设置",
                                summary = "浅深色、Monet 动态取色、毛玻璃与悬浮底栏",
                                endActions = {
                                    Text(modeLabel, fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
                                },
                                onClick = onOpenThemeSettings
                            )
                            ArrowPreference(
                                title = "关于 咫尺",
                                summary = "Nearwave · 设备指纹与最小权限安全策略",
                                endActions = {
                                    Text("0.2.3", fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
                                },
                                onClick = onOpenAbout
                            )
                        }

                        Spacer(Modifier.height(bottomInnerPadding))
                    }
                }
            }
        }
    }
}
