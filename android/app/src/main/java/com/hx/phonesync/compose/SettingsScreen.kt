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
    xposedEnabled: Boolean,
    onToggleXposed: (Boolean) -> Unit,
    colorMode: Int,
    onEditPcIp: () -> Unit,
    onUnpair: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenThemeSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    onWidgetHint: () -> Unit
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
                        if (pcIp.isNotEmpty()) {
                            ArrowPreference(
                                title = "解除电脑配对",
                                summary = "清除本地信任证书并停止后台同步",
                                onClick = onUnpair
                            )
                        }
                        SwitchPreference(
                            title = "LSPosed 无感同步",
                            summary = if (xposedEnabled) "即时生效，无需 KSU Root 授权" else "已暂停（仅小组件 / 磁贴 / 分享）",
                            checked = xposedEnabled,
                            onCheckedChange = onToggleXposed
                        )
                        ArrowPreference(
                            title = "通知与媒体权限",
                            summary = "用于后台同步状态、快传进度与相册监听",
                            onClick = onRequestPermissions
                        )
                        ArrowPreference(
                            title = "桌面小组件",
                            summary = "长按桌面搜索 咫尺 / Nearwave 一键推送",
                            onClick = onWidgetHint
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
                                Text("0.2.0", fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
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
