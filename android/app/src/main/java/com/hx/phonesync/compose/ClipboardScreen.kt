package com.hx.phonesync.compose

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hx.phonesync.sync.RemoteClipboardEntry
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Clipboard
import top.yukonga.miuix.kmp.icon.symbol.CloseSmall
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.PinFill
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.WifiOff
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ClipboardScreen(
    enableBlur: Boolean,
    isDark: Boolean,
    bottomInnerPadding: Dp,
    items: List<RemoteClipboardEntry>,
    online: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    filter: String,
    onFilterChange: (String) -> Unit,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    loadThumbBytes: (Long, File, (Bitmap?) -> Unit) -> Unit,
    thumbDir: File,
    onItemTap: (RemoteClipboardEntry) -> Unit,
    onDownload: (RemoteClipboardEntry) -> Unit,
    onCopy: (RemoteClipboardEntry) -> Unit,
    onTogglePin: (RemoteClipboardEntry) -> Unit,
    onDelete: (RemoteClipboardEntry) -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = if (enableBlur && isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val colors = MiuixTheme.colorScheme
    val showActionDialog = remember { mutableStateOf(false) }
    var selectedItem by remember { mutableStateOf<RemoteClipboardEntry?>(null) }
    val ptrState = rememberPullToRefreshState()
    val filterTabs = remember { listOf("all" to "全部", "phone" to "手机", "pc" to "电脑") }
    // Immediate local filtering prevents jarring stale-list flash while async PC query returns
    val displayedItems = remember(items, filter, query) {
        val q = query.trim().lowercase(Locale.getDefault())
        items.filter { entry ->
            val matchFilter = when (filter) {
                "phone" -> entry.isPhone
                "pc" -> !entry.isPhone
                else -> true
            }
            val matchQuery = q.isEmpty() || entry.text.lowercase(Locale.getDefault()).contains(q)
            matchFilter && matchQuery
        }
    }

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "剪贴板",
                actions = {
                    if (online) {
                        IconButton(onClick = onRefresh) {
                            Symbol(
                                symbol = MiuixIcons.Symbol.Refresh,
                                contentDescription = "刷新",
                                tint = colors.onSurface,
                                modifier = Modifier.size(21.dp)
                            )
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
                            TextField(
                                value = query,
                                onValueChange = onQueryChange,
                                label = "搜索剪贴板历史...",
                                leadingIcon = {
                                    Symbol(
                                        symbol = MiuixIcons.Symbol.Search,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariantSummary,
                                        modifier = Modifier.padding(start = 12.dp, end = 4.dp).size(18.dp)
                                    )
                                },
                                trailingIcon = {
                                    if (query.isNotEmpty()) {
                                        Symbol(
                                            symbol = MiuixIcons.Symbol.CloseSmall,
                                            contentDescription = "清空",
                                            tint = colors.onSurfaceVariantSummary,
                                            modifier = Modifier
                                                .padding(end = 12.dp)
                                                .size(18.dp)
                                                .clickable { onQueryChange("") }
                                        )
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            SegmentedFilterBar(
                                labels = filterTabs.map { it.second },
                                selectedIndex = filterTabs.indexOfFirst { it.first == filter }.coerceAtLeast(0),
                                onSelect = { idx -> onFilterChange(filterTabs[idx].first) }
                            )

                            if (displayedItems.isEmpty()) {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    when {
                                        !online && filter == "pc" -> EmptyStateBlock(
                                            symbol = MiuixIcons.Symbol.WifiOff,
                                            title = "电脑当前未连接",
                                            subtitle = "连接电脑后即可查看 Windows 剪贴板历史"
                                        )
                                        query.isNotEmpty() -> EmptyStateBlock(
                                            symbol = MiuixIcons.Symbol.Search,
                                            title = "未找到匹配记录",
                                            subtitle = "换个关键词试试看"
                                        )
                                        else -> EmptyStateBlock(
                                            symbol = MiuixIcons.Symbol.Clipboard,
                                            title = "暂无剪贴板记录",
                                            subtitle = "复制文本、截图或文件后将实时同步到这里"
                                        )
                                    }
                                }
                            } else {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        displayedItems.forEachIndexed { idx, entry ->
                                            val isImage = entry.mime.startsWith("image/", ignoreCase = true)
                                            val isFile = entry.mime.equals("file/ref", ignoreCase = true)
                                            val tagColor = if (entry.isPhone) NearwavePalette.phoneTag(isDark) else NearwavePalette.pcTag(isDark)

                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .combinedClickable(
                                                        onClick = { onItemTap(entry) },
                                                        onLongClick = {
                                                            if (online && entry.id > 0L) {
                                                                selectedItem = entry
                                                                showActionDialog.value = true
                                                            }
                                                        }
                                                    )
                                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                                            ) {
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    when {
                                                        isImage -> {
                                                            var bmp by remember(entry.id) { mutableStateOf<Bitmap?>(null) }
                                                            var failed by remember(entry.id) { mutableStateOf(false) }
                                                            LaunchedEffect(entry.id) {
                                                                val diskFile = File(thumbDir, "${entry.id}.jpg")
                                                                if (diskFile.exists() && diskFile.length() > 0L) {
                                                                    val decoded = runCatching { BitmapFactory.decodeFile(diskFile.absolutePath) }.getOrNull()
                                                                    bmp = decoded
                                                                    if (decoded == null) failed = true
                                                                } else {
                                                                    loadThumbBytes(entry.id, diskFile) { loaded ->
                                                                        bmp = loaded
                                                                        if (loaded == null) failed = true
                                                                    }
                                                                }
                                                            }
                                                            Box(
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .height(if (failed && bmp == null) 56.dp else 148.dp)
                                                                    .squircleClip(14.dp)
                                                                    .background(colors.surfaceVariant),
                                                                contentAlignment = Alignment.Center
                                                            ) {
                                                                bmp?.let {
                                                                    Image(
                                                                        bitmap = it.asImageBitmap(),
                                                                        contentDescription = entry.text,
                                                                        contentScale = ContentScale.Fit,
                                                                        modifier = Modifier.fillMaxSize()
                                                                    )
                                                                } ?: Text(
                                                                    text = if (failed) "${entry.text}（文件已离线或已移动）" else entry.text,
                                                                    fontSize = 12.sp,
                                                                    color = colors.onSurfaceVariantSummary,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    modifier = Modifier.padding(horizontal = 12.dp)
                                                                )
                                                            }
                                                        }
                                                        isFile -> {
                                                            val ext = entry.text.substringAfterLast('.', "").uppercase(Locale.US)
                                                            val (icon, tint) = fileIconAndColor(ext, entry.sizeBytes)
                                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                                MiuixIconBadge(icon, tint, size = 38)
                                                                Spacer(Modifier.width(12.dp))
                                                                Column(Modifier.weight(1f)) {
                                                                    Text(
                                                                        text = entry.text,
                                                                        fontSize = 15.sp,
                                                                        fontWeight = FontWeight.Medium,
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                        color = colors.onSurface
                                                                    )
                                                                    Text(
                                                                        text = if (ext.isEmpty() && entry.sizeBytes == 0L) "文件夹"
                                                                        else "${if (ext.isEmpty()) "文件" else ext} · ${formatSize(entry.sizeBytes)}",
                                                                        fontSize = 12.sp,
                                                                        color = colors.onSurfaceVariantSummary
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        else -> {
                                                            Text(
                                                                text = entry.text,
                                                                fontSize = 14.5.sp,
                                                                lineHeight = 20.sp,
                                                                maxLines = 3,
                                                                overflow = TextOverflow.Ellipsis,
                                                                color = colors.onSurface
                                                            )
                                                        }
                                                    }

                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        if (filter == "all") {
                                                            Box(
                                                                modifier = Modifier
                                                                    .clip(CircleShape)
                                                                    .background(tagColor.copy(alpha = 0.13f))
                                                                    .padding(horizontal = 7.dp, vertical = 1.5.dp)
                                                            ) {
                                                                Text(
                                                                    text = if (entry.isPhone) "手机" else "电脑",
                                                                    fontSize = 10.5.sp,
                                                                    fontWeight = FontWeight.Medium,
                                                                    color = tagColor
                                                                )
                                                            }
                                                        }
                                                        if (entry.updatedAt > 0L) {
                                                            Text(
                                                                text = formatClipRelativeTime(entry.updatedAt),
                                                                fontSize = 11.5.sp,
                                                                color = colors.onSurfaceVariantSummary
                                                            )
                                                        }
                                                        if (entry.pinned) {
                                                            Row(
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                                                            ) {
                                                                Symbol(
                                                                    symbol = MiuixIcons.Symbol.PinFill,
                                                                    contentDescription = null,
                                                                    tint = colors.primary,
                                                                    modifier = Modifier.size(12.dp)
                                                                )
                                                                Text(
                                                                    text = "已置顶",
                                                                    fontSize = 11.5.sp,
                                                                    color = colors.primary,
                                                                    fontWeight = FontWeight.Medium
                                                                )
                                                            }
                                                        }
                                                    }
                                                }

                                                // Dedicated one-tap Copy / Download button for immediate clarity
                                                if (!isImage) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(34.dp)
                                                            .squircleClip(10.dp)
                                                            .background(colors.surfaceVariant)
                                                            .clickable { onCopy(entry) },
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Symbol(
                                                            symbol = MiuixIcons.Symbol.Copy,
                                                            contentDescription = "复制",
                                                            tint = colors.onSurface,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                } else if (online && entry.id > 0L) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(34.dp)
                                                            .squircleClip(10.dp)
                                                            .background(colors.surfaceVariant)
                                                            .clickable { onDownload(entry) },
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Symbol(
                                                            symbol = MiuixIcons.Symbol.Download,
                                                            contentDescription = "保存图片",
                                                            tint = colors.onSurface,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                }
                                            }
                                            if (idx < displayedItems.lastIndex) {
                                                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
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

    selectedItem?.let { entry ->
        val isImage = entry.mime.startsWith("image/", ignoreCase = true)
        val isFile = entry.mime.equals("file/ref", ignoreCase = true)
        WindowDialog(
            show = showActionDialog.value,
            title = entry.text.take(30),
            onDismissRequest = { showActionDialog.value = false }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (isImage || isFile) {
                    ArrowPreference(
                        title = "保存到手机",
                        summary = "Download/PhoneSync",
                        onClick = {
                            showActionDialog.value = false
                            onDownload(entry)
                        }
                    )
                }
                if (!isImage) {
                    ArrowPreference(
                        title = if (isFile) "复制文件名" else "复制内容",
                        onClick = {
                            showActionDialog.value = false
                            onCopy(entry)
                        }
                    )
                }
                ArrowPreference(
                    title = if (entry.pinned) "取消置顶" else "置顶",
                    onClick = {
                        showActionDialog.value = false
                        onTogglePin(entry)
                    }
                )
                ArrowPreference(
                    title = "从历史记录删除",
                    onClick = {
                        showActionDialog.value = false
                        onDelete(entry)
                    }
                )
                Spacer(Modifier.height(8.dp))
                TextButton(
                    text = "取消",
                    onClick = { showActionDialog.value = false },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

internal fun fileIconAndColor(ext: String, sizeBytes: Long): Pair<ImageVector, Color> = when (ext) {
    "" -> if (sizeBytes == 0L) Icons.Rounded.Folder to Color(0xFFF59E0B) else Icons.AutoMirrored.Rounded.InsertDriveFile to Color(0xFF64748B)
    "MP4", "MKV", "MOV", "AVI", "WEBM", "FLV" -> Icons.Rounded.Movie to Color(0xFF8B5CF6)
    "MP3", "FLAC", "WAV", "M4A", "OGG", "AAC" -> Icons.Rounded.AudioFile to Color(0xFFEC4899)
    "ZIP", "RAR", "7Z", "TAR", "GZ" -> Icons.Rounded.Archive to Color(0xFFF97316)
    "PDF" -> Icons.Rounded.PictureAsPdf to Color(0xFFEF4444)
    "XLS", "XLSX", "CSV" -> Icons.Rounded.TableChart to Color(0xFF10B981)
    "GO", "CS", "KT", "JAVA", "JS", "TS", "PY", "JSON", "XML", "YAML", "YML", "SQL", "SH", "HTML", "CSS" ->
        Icons.Rounded.Code to Color(0xFF14B8A6)
    "DOC", "DOCX", "TXT", "MD", "RTF", "PPT", "PPTX" -> Icons.Rounded.Description to Color(0xFF3B82F6)
    else -> Icons.AutoMirrored.Rounded.InsertDriveFile to Color(0xFF64748B)
}

internal fun formatSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

internal fun formatClipRelativeTime(ms: Long): String {
    if (ms <= 0L) return ""
    val diff = System.currentTimeMillis() - ms
    if (diff < 60_000L) return "刚刚"
    if (diff < 3_600_000L) return "${diff / 60_000L} 分钟前"
    return SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(ms))
}

/**
 * Crisp HyperOS-style segmented filter pill: exact equal widths on frame 1 (zero LazyRow jump)
 * with a non-bouncy spring-gliding selection capsule.
 */
@Composable
private fun SegmentedFilterBar(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val colors = MiuixTheme.colorScheme
    val count = labels.size.coerceAtLeast(1)
    val safeIndex = selectedIndex.coerceIn(0, count - 1)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .squircleClip(12.dp)
            .background(colors.surfaceVariant)
            .padding(3.dp)
    ) {
        val segmentWidth = maxWidth / count
        val indicatorOffset by animateDpAsState(
            targetValue = segmentWidth * safeIndex,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium
            ),
            label = "segment_slide"
        )
        Box(
            modifier = Modifier
                .offset(x = indicatorOffset)
                .width(segmentWidth)
                .fillMaxHeight()
                .squircleClip(9.dp)
                .background(colors.surfaceContainer)
        )
        Row(modifier = Modifier.fillMaxSize()) {
            labels.forEachIndexed { idx, label ->
                val selected = idx == safeIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(idx) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        fontSize = 13.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) colors.onSurface else colors.onSurfaceVariantSummary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
