package com.hx.phonesync.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hx.phonesync.sync.PcDrive
import com.hx.phonesync.sync.PcFsEntry
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AddFolder
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Computer
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.FolderFill
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.UploadCloud
import top.yukonga.miuix.kmp.icon.symbol.WifiOff
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import java.util.Locale

@Composable
fun FilesScreen(
    enableBlur: Boolean,
    bottomInnerPadding: Dp,
    online: Boolean,
    currentPath: String,
    drives: List<PcDrive>,
    entries: List<PcFsEntry>,
    errorText: String?,
    isRefreshing: Boolean,
    onNavigate: (String) -> Unit,
    onGoUp: () -> Unit,
    onRefresh: () -> Unit,
    onReconnect: () -> Unit,
    onDownload: (PcFsEntry) -> Unit,
    onUploadClick: () -> Unit,
    onMkdirClick: () -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val colors = MiuixTheme.colorScheme
    val ptrState = rememberPullToRefreshState()

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "电脑文件",
                actions = {
                    if (online) {
                        if (currentPath.isNotEmpty()) {
                            IconButton(onClick = onMkdirClick) {
                                Symbol(MiuixIcons.Symbol.AddFolder, "新建文件夹", tint = colors.onSurface, modifier = Modifier.size(21.dp))
                            }
                            IconButton(onClick = onUploadClick) {
                                Symbol(MiuixIcons.Symbol.UploadCloud, "上传文件", tint = colors.onSurface, modifier = Modifier.size(21.dp))
                            }
                        }
                        IconButton(onClick = onRefresh) {
                            Symbol(MiuixIcons.Symbol.Refresh, "刷新", tint = colors.onSurface, modifier = Modifier.size(21.dp))
                        }
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        popupHost = {}
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.fillMaxSize().layerBackdrop(backdrop) else Modifier.fillMaxSize()) {
            PullToRefresh(
                isRefreshing = isRefreshing,
                onRefresh = onRefresh,
                pullToRefreshState = ptrState,
                topAppBarScrollBehavior = scrollBehavior,
                contentPadding = PaddingValues(top = innerPadding.calculateTopPadding())
            ) {
                LazyColumn(
                    modifier = Modifier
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
                            modifier = Modifier.padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (online) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (currentPath.isNotEmpty()) {
                                        Box(
                                            modifier = Modifier
                                                .squircleClip(10.dp)
                                                .background(colors.surfaceVariant)
                                                .clickable(onClick = onGoUp)
                                                .padding(horizontal = 10.dp, vertical = 7.dp)
                                        ) {
                                            Symbol(
                                                symbol = MiuixIcons.Symbol.Back,
                                                contentDescription = "返回上级",
                                                tint = colors.onSurface,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    BreadcrumbPill("此电脑", active = currentPath.isEmpty()) { onNavigate("") }
                                    if (currentPath.isNotEmpty()) {
                                        val parts = currentPath.split('\\').filter { it.isNotEmpty() }
                                        var acc = ""
                                        parts.forEachIndexed { idx, part ->
                                            acc = if (idx == 0) "$part\\" else "$acc$part\\"
                                            val target = acc
                                            Icon(
                                                Icons.Rounded.ChevronRight,
                                                null,
                                                tint = colors.onSurfaceVariantSummary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            BreadcrumbPill(part, active = idx == parts.lastIndex) { onNavigate(target) }
                                        }
                                    }
                                }
                            }

                            when {
                                !online -> Card(modifier = Modifier.fillMaxWidth()) {
                                    EmptyStateBlock(
                                        symbol = MiuixIcons.Symbol.WifiOff,
                                        title = "电脑当前未连接",
                                        subtitle = "建立加密连接后即可安全浏览并传输电脑磁盘文件",
                                        action = {
                                            TextButton(
                                                text = "重新连接电脑",
                                                onClick = onReconnect,
                                                colors = ButtonDefaults.textButtonColorsPrimary()
                                            )
                                        }
                                    )
                                }
                                !errorText.isNullOrEmpty() -> Card(modifier = Modifier.fillMaxWidth()) {
                                    EmptyStateBlock(
                                        symbol = MiuixIcons.Symbol.Folder,
                                        title = "读取目录失败",
                                        subtitle = errorText,
                                        tint = Color(0xFFEF4444),
                                        action = {
                                            TextButton(text = "重试", onClick = onRefresh)
                                        }
                                    )
                                }
                                currentPath.isEmpty() -> {
                                    SmallTitle(text = "电脑本地磁盘")
                                    if (drives.isEmpty()) {
                                        Card(modifier = Modifier.fillMaxWidth()) {
                                            EmptyStateBlock(
                                                symbol = MiuixIcons.Symbol.Computer,
                                                title = "正在读取磁盘列表...",
                                                subtitle = "自动跳过 Z:\\ 虚拟挂载盘以防循环"
                                            )
                                        }
                                    } else {
                                        Card(modifier = Modifier.fillMaxWidth()) {
                                            Column(Modifier.fillMaxWidth()) {
                                                drives.forEachIndexed { idx, d ->
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .clickable { onNavigate(d.path) }
                                                            .padding(horizontal = 16.dp, vertical = 14.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        MiuixSymbolBadge(
                                                            symbol = MiuixIcons.Symbol.Computer,
                                                            tint = colors.primary,
                                                            size = 40.dp
                                                        )
                                                        Spacer(Modifier.width(14.dp))
                                                        Column(Modifier.weight(1f)) {
                                                            Text(
                                                                "本地磁盘 (${d.name})",
                                                                fontSize = 15.5.sp,
                                                                fontWeight = FontWeight.Medium,
                                                                color = colors.onSurface
                                                            )
                                                            Text(
                                                                d.path,
                                                                fontSize = 12.sp,
                                                                color = colors.onSurfaceVariantSummary
                                                            )
                                                        }
                                                        Icon(Icons.Rounded.ChevronRight, null, tint = colors.onSurfaceVariantSummary)
                                                    }
                                                    if (idx < drives.lastIndex) {
                                                        HorizontalDivider(modifier = Modifier.padding(start = 70.dp, end = 16.dp))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                entries.isEmpty() -> Card(modifier = Modifier.fillMaxWidth()) {
                                    EmptyStateBlock(
                                        symbol = MiuixIcons.Symbol.Folder,
                                        title = "空文件夹",
                                        subtitle = "可以点击右上角上传文件或新建文件夹"
                                    )
                                }
                                else -> {
                                    SmallTitle(text = "共 ${entries.size} 项")
                                    Card(modifier = Modifier.fillMaxWidth()) {
                                        Column(Modifier.fillMaxWidth()) {
                                            entries.forEachIndexed { idx, e ->
                                                val ext = if (e.isDir) "" else e.name.substringAfterLast('.', "").uppercase(Locale.US)
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clickable {
                                                            if (e.isDir) onNavigate(e.path) else onDownload(e)
                                                        }
                                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    if (e.isDir) {
                                                        MiuixSymbolBadge(
                                                            symbol = MiuixIcons.Symbol.FolderFill,
                                                            tint = Color(0xFFF59E0B),
                                                            size = 38.dp
                                                        )
                                                    } else {
                                                        val (icon, tint) = fileIconAndColor(ext, e.size)
                                                        MiuixIconBadge(icon, tint, size = 38)
                                                    }
                                                    Spacer(Modifier.width(12.dp))
                                                    Column(Modifier.weight(1f)) {
                                                        Text(
                                                            e.name,
                                                            fontSize = 15.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            color = colors.onSurface
                                                        )
                                                        Text(
                                                            if (e.isDir) "文件夹" else "${formatSize(e.size)} · 点按断点下载",
                                                            fontSize = 12.sp,
                                                            color = colors.onSurfaceVariantSummary
                                                        )
                                                    }
                                                    if (e.isDir) {
                                                        Icon(Icons.Rounded.ChevronRight, null, tint = colors.onSurfaceVariantSummary)
                                                    } else {
                                                        Symbol(
                                                            symbol = MiuixIcons.Symbol.Download,
                                                            contentDescription = "下载",
                                                            tint = colors.onSurfaceVariantSummary,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                    }
                                                }
                                                if (idx < entries.lastIndex) {
                                                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp, end = 16.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(bottomInnerPadding))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BreadcrumbPill(label: String, active: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .squircleClip(10.dp)
            .background(if (active) colors.primary.copy(alpha = 0.14f) else colors.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = if (active) colors.primary else colors.onSurface
        )
    }
}
