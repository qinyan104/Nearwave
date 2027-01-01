package com.hx.phonesync.compose

import androidx.compose.foundation.layout.Box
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
 * Exact structural copy of tiann/KernelSU SettingsMiuix.kt:
 * Per-page Scaffold + GlassTopAppBar + grouped Cards without redundant dividers.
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
    onOpenConnLog: () -> Unit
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
                    .padding(horizontal = 12.dp),
                contentPadding = innerPadding,
                overscrollEffect = null
            ) {
                item {
                    Card(
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .fillMaxWidth()
                    ) {
                        ArrowPreference(
                            title = "电脑 IP 与重新配对",
                            summary = if (pcIp.isNotEmpty()) "当前：$pcIp" else "未配置电脑 IP",
                            onClick = onEditPcIp
                        )
                        SwitchPreference(
                            title = "无障碍自动剪贴板（实验）",
                            summary = when {
                                a11yEnabled && a11yReady && overlayReady -> "免 Root / 免 Shizuku，检测到复制动作后透明窗自动读取"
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
                                    "解锁屏幕时再读一次剪贴板，补上没被实时抓到的那次复制（内容未变不重复推送）"
                                } else {
                                    "已关闭：只依赖实时触发，漏抓即错过"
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
                                summary = "允许后台静默拉起 0.05s 透明窗合法读取剪贴板（小米/HyperOS 还需开启「后台弹出界面」）",
                                onClick = onOpenOverlaySettings
                            )
                        }
                        ArrowPreference(
                            title = "连接记录",
                            summary = "查看最近与电脑断开 / 重连的时间",
                            onClick = onOpenConnLog
                        )
                        ArrowPreference(
                            title = "通知与媒体权限",
                            summary = "用于后台同步状态、快传进度与相册监听",
                            onClick = onRequestPermissions
                        )
                    }

                    Card(
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .fillMaxWidth()
                    ) {
                        ArrowPreference(
                            title = "主题设置",
                            summary = "配色、Monet 动态取色、渐进模糊、悬浮底栏",
                            endActions = {
                                Text(modeLabel, fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
                            },
                            onClick = onOpenThemeSettings
                        )
                        ArrowPreference(
                            title = "关于 咫尺",
                            summary = "Nearwave · 版本、设备信息与安全策略",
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
