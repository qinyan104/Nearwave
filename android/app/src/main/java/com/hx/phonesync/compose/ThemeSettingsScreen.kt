package com.hx.phonesync.compose

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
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
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun ThemeSettingsScreen(
    colorMode: Int,
    onColorModeChange: (Int) -> Unit,
    enableMonet: Boolean,
    onEnableMonetChange: (Boolean) -> Unit,
    enableBlur: Boolean,
    onEnableBlurChange: (Boolean) -> Unit,
    floatingNavBar: Boolean,
    onFloatingNavBarChange: (Boolean) -> Unit,
    onBack: () -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val supportsMonet = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val isSystem = colorMode == 0
    val usesDark = colorMode == 2 || (isSystem && isSystemInDarkTheme())
    val context = LocalContext.current

    val lightPreviewColors = if (enableMonet && supportsMonet) {
        val seed = Color(ContextCompat.getColor(context, android.R.color.system_accent1_600))
        remember(seed) { ThemeController(colorSchemeMode = ColorSchemeMode.MonetLight, keyColor = seed, isDark = false) }.currentColors()
    } else null
    val darkPreviewColors = if (enableMonet && supportsMonet) {
        val seed = Color(ContextCompat.getColor(context, android.R.color.system_accent1_300))
        remember(seed) { ThemeController(colorSchemeMode = ColorSchemeMode.MonetDark, keyColor = seed, isDark = true) }.currentColors()
    } else null

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "主题设置",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Symbol(MiuixIcons.Symbol.Back, "返回", tint = MiuixTheme.colorScheme.onSurface, modifier = Modifier.size(22.dp))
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
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                                .selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            ThemeModePreview(
                                title = "浅色",
                                dark = false,
                                colors = lightPreviewColors,
                                selected = !usesDark,
                                onClick = { onColorModeChange(1) },
                                modifier = Modifier.weight(1f)
                            )
                            ThemeModePreview(
                                title = "深色",
                                dark = true,
                                colors = darkPreviewColors,
                                selected = usesDark,
                                onClick = { onColorModeChange(2) },
                                modifier = Modifier.weight(1f)
                            )
                        }

                        SmallTitle(text = "配色")
                        Card(modifier = Modifier.fillMaxWidth()) {
                            SwitchPreference(
                                title = "跟随系统",
                                checked = isSystem,
                                onCheckedChange = { follow ->
                                    onColorModeChange(if (follow) 0 else if (usesDark) 2 else 1)
                                }
                            )
                            SwitchPreference(
                                title = "启用 Monet 动态取色",
                                summary = if (supportsMonet) "由 ThemeController 实时生成完整色盘" else "需要 Android 12 及以上系统",
                                checked = enableMonet && supportsMonet,
                                enabled = supportsMonet,
                                onCheckedChange = onEnableMonetChange
                            )
                        }

                        SmallTitle(text = "效果与导航")
                        Card(modifier = Modifier.fillMaxWidth()) {
                            SwitchPreference(
                                title = "渐进毛玻璃模糊",
                                summary = "在顶栏启用 GlassTopAppBar 实时模糊",
                                checked = enableBlur,
                                onCheckedChange = onEnableBlurChange
                            )
                            SwitchPreference(
                                title = "悬浮底栏",
                                summary = "切换为圆角胶囊悬浮导航栏",
                                checked = floatingNavBar,
                                onCheckedChange = onFloatingNavBarChange
                            )
                        }

                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeModePreview(
    title: String,
    dark: Boolean,
    colors: Colors?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = MiuixTheme.colorScheme.primary
    Card(
        modifier = modifier.selectable(
            selected = selected,
            interactionSource = null,
            indication = null,
            role = Role.RadioButton,
            onClick = onClick
        ),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(bottom = 6.dp),
        colors = CardDefaults.defaultColors(color = Color.Transparent)
    ) {
        ThemeModeIllustration(
            dark = dark,
            colors = colors,
            modifier = Modifier
                .fillMaxWidth()
                .squircleBorder(3.dp, if (selected) accent else Color.Transparent, 24.dp)
                .padding(6.dp)
        )
        Text(
            text = title,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            color = if (selected) accent else MiuixTheme.colorScheme.onSurfaceSecondary,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ThemeModeIllustration(
    dark: Boolean,
    colors: Colors?,
    modifier: Modifier = Modifier
) {
    val gradient = remember { Brush.verticalGradient(listOf(Color(0xFF406EFF), Color(0xFF55B9FA))) }
    val panelColor = if (dark) Color.Black.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.22f)
    val lineColor = if (dark) Color.White.copy(alpha = 0.35f) else Color(0xFF285ABC).copy(alpha = 0.58f)
    Canvas(
        modifier = modifier
            .aspectRatio(1.1f)
            .squircleClip(18.dp)
    ) {
        if (colors == null) drawRect(brush = gradient) else drawRect(color = colors.background)
        val unitX = size.width / 680f
        val unitY = size.height / 680f
        val cornerUnit = minOf(unitX, unitY)
        repeat(2) { panel ->
            val top = 140f + 216f * panel
            val containerColor = if (panel == 0) colors?.secondaryContainerVariant else colors?.surfaceContainer
            val contentColor = if (panel == 0) colors?.onSecondaryContainerVariant else colors?.onSurfaceContainer
            drawRoundRect(
                color = containerColor ?: panelColor,
                topLeft = Offset(52f * unitX, top * unitY),
                size = Size(576f * unitX, 176f * unitY),
                cornerRadius = CornerRadius(44f * cornerUnit)
            )
            repeat(2) { line ->
                drawRoundRect(
                    color = contentColor ?: lineColor,
                    topLeft = Offset(112f * unitX, (top + 52f + 48f * line) * unitY),
                    size = Size((if (line == 0) 452f else 304f) * unitX, 24f * unitY),
                    cornerRadius = CornerRadius(12f * cornerUnit)
                )
            }
        }
    }
}
