package com.hx.phonesync.compose

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.hx.phonesync.protocol.PairUriParser
import com.hx.phonesync.sync.ConnectionSnapshot
import com.hx.phonesync.sync.PcDrive
import com.hx.phonesync.sync.PcFsEntry
import com.hx.phonesync.sync.RemoteClipboardEntry
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.FloatingNavigationBar
import top.yukonga.miuix.kmp.basic.FloatingNavigationBarItem
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Clipboard
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.FolderFill
import top.yukonga.miuix.kmp.icon.symbol.Home
import top.yukonga.miuix.kmp.icon.symbol.HomeFill
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.SettingsFill
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import java.io.File

data class TransferProgressState(
    val title: String,
    val fileName: String,
    val progress: Float,
    val indeterminate: Boolean,
    val detail: String
)

enum class AppTab(val label: String, val topTitle: String) {
    HOME("概览", "咫尺"),
    CLIPBOARD("剪贴板", "剪贴板"),
    FILES("文件", "电脑文件"),
    SETTINGS("设置", "设置")
}

enum class SettingsSubPage(val topTitle: String) {
    NONE(""),
    THEME("主题设置"),
    CONNLOG("连接记录"),
    DIAGNOSTICS("网络一键体检"),
    BACKUP("相册增量备份"),
    ABOUT("关于")
}

/**
 * Outer shell modeled directly after HyperOS / MIUIX architecture:
 * Each tab owns its own Scaffold + MiuixScrollBehavior + GlassTopAppBar + layerBackdrop.
 * Bottom bar sits cleanly as an overlay at the bottom edge.
 */
@Composable
fun PhoneSyncApp(
    selectedTab: AppTab,
    onSelectTab: (AppTab) -> Unit,
    settingsSubPage: SettingsSubPage,
    onSetSettingsSubPage: (SettingsSubPage) -> Unit,
    colorMode: Int,
    onColorModeChange: (Int) -> Unit,
    enableMonet: Boolean,
    onEnableMonetChange: (Boolean) -> Unit,
    enableBlur: Boolean,
    onEnableBlurChange: (Boolean) -> Unit,
    floatingNavBar: Boolean,
    onFloatingNavBarChange: (Boolean) -> Unit,
    connState: ConnectionSnapshot,
    pcIp: String,
    pcName: String,
    pcWallpaper: Bitmap?,
    cacheCount: Int,
    a11yEnabled: Boolean,
    a11yReady: Boolean,
    overlayReady: Boolean,
    catchupEnabled: Boolean,
    deviceId: String,
    fingerprint: String,
    recentClips: List<RemoteClipboardEntry>,
    clipItems: List<RemoteClipboardEntry>,
    clipQuery: String,
    onClipQueryChange: (String) -> Unit,
    clipFilter: String,
    onClipFilterChange: (String) -> Unit,
    clipRefreshing: Boolean,
    onClipRefresh: () -> Unit,
    thumbDir: File,
    loadThumbBytes: (Long, File, (Bitmap?) -> Unit) -> Unit,
    currentPath: String,
    drives: List<PcDrive>,
    fsEntries: List<PcFsEntry>,
    fsError: String?,
    fsRefreshing: Boolean,
    transferProgress: TransferProgressState?,
    showPairDialog: Boolean,
    onDismissPairDialog: () -> Unit,
    onPushNow: () -> Unit,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    onDiscoverReconnect: () -> Unit,
    onBatchSync: () -> Unit,
    onPair: (String, String, String, (() -> Unit)?) -> Unit,
    onSaveIpAndReconnect: (String) -> Unit,
    onClipTap: (RemoteClipboardEntry) -> Unit,
    onClipDownload: (RemoteClipboardEntry) -> Unit,
    onClipCopy: (RemoteClipboardEntry) -> Unit,
    onClipPin: (RemoteClipboardEntry) -> Unit,
    onClipDelete: (RemoteClipboardEntry) -> Unit,
    onFsNavigate: (String) -> Unit,
    onFsGoUp: () -> Unit,
    onFsRefresh: () -> Unit,
    onFsDownload: (PcFsEntry) -> Unit,
    onFsUploadClick: () -> Unit,
    onFsMkdir: (String) -> Unit,
    onToggleA11y: (Boolean) -> Unit,
    onToggleCatchup: (Boolean) -> Unit,
    onOpenA11ySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onEditPcIp: () -> Unit,
    onUnpair: () -> Unit,
    onRequestPermissions: () -> Unit,
    onWidgetHint: () -> Unit
) {
    var showMkdir by remember { mutableStateOf(false) }
    var showUnpairConfirm by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current

    // Shared offline ZXing QR scanner launcher (usable directly from HomeScreen and Pair dialog)
    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@rememberLauncherForActivityResult
        val parsed = PairUriParser.parse(raw)
        if (parsed == null) {
            Toast.makeText(context, "未识别到有效的咫尺配对二维码", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        onPair(parsed.ip, parsed.code, parsed.fingerprintPrefix, onDismissPairDialog)
    }
    val launchQrScan: () -> Unit = {
        val opts = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("扫描电脑托盘面板中的配对二维码")
            .setBeepEnabled(false)
            .setOrientationLocked(true)
            // Support both classic dark-on-light and frosted white-on-dark glass QR codes
            .addExtra(Intents.Scan.SCAN_TYPE, Intents.Scan.MIXED_SCAN)
        qrLauncher.launch(opts)
    }

    val systemDark = isSystemInDarkTheme()
    val isDark = when (colorMode) {
        1 -> false
        2 -> true
        else -> systemDark
    }
    val useMonet = enableMonet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val schemeMode = when {
        useMonet && colorMode == 1 -> ColorSchemeMode.MonetLight
        useMonet && colorMode == 2 -> ColorSchemeMode.MonetDark
        useMonet -> ColorSchemeMode.MonetSystem
        colorMode == 1 -> ColorSchemeMode.Light
        colorMode == 2 -> ColorSchemeMode.Dark
        else -> ColorSchemeMode.System
    }

    val monetSeed = if (useMonet) {
        val accentRes = if (isDark) android.R.color.system_accent1_300 else android.R.color.system_accent1_600
        Color(ContextCompat.getColor(context, accentRes))
    } else null
    val themeController = remember(schemeMode, isDark, monetSeed) {
        ThemeController(
            colorSchemeMode = schemeMode,
            keyColor = monetSeed,
            isDark = isDark
        )
    }

    val inSubPage = settingsSubPage != SettingsSubPage.NONE
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomInnerPadding = navInset + if (floatingNavBar) 88.dp else 72.dp
    val stateHolder = rememberSaveableStateHolder()

    val navIcons = remember {
        mapOf(
            AppTab.HOME to (MiuixIcons.Symbol.Home.toImageVector() to MiuixIcons.Symbol.HomeFill.toImageVector()),
            AppTab.CLIPBOARD to (MiuixIcons.Symbol.Clipboard.toImageVector() to MiuixIcons.Symbol.Clipboard.toImageVector()),
            AppTab.FILES to (MiuixIcons.Symbol.Folder.toImageVector() to MiuixIcons.Symbol.FolderFill.toImageVector()),
            AppTab.SETTINGS to (MiuixIcons.Symbol.Settings.toImageVector() to MiuixIcons.Symbol.SettingsFill.toImageVector())
        )
    }
    val navTabs = listOf(AppTab.HOME, AppTab.CLIPBOARD, AppTab.FILES, AppTab.SETTINGS)

    MiuixTheme(controller = themeController) {
        LaunchedEffect(isDark) {
            val window = (context as? Activity)?.window ?: return@LaunchedEffect
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }

        Box(modifier = Modifier.fillMaxSize()) {
            // Main 4 bottom-nav tabs: crisp instant switch (zero GlassTopAppBar ghosting or blur flicker)
            stateHolder.SaveableStateProvider(selectedTab.name) {
                when (selectedTab) {
                    AppTab.HOME -> HomeScreen(
                        enableBlur = enableBlur,
                        isDark = isDark,
                        bottomInnerPadding = bottomInnerPadding,
                        connState = connState,
                        pcIp = pcIp,
                        pcName = pcName,
                        pcWallpaper = pcWallpaper,
                        cacheCount = cacheCount,
                        recentClips = recentClips,
                        a11yEnabled = a11yEnabled,
                        a11yReady = a11yReady,
                        overlayReady = overlayReady,
                        onPushNow = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onPushNow()
                        },
                        onDisconnect = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onDisconnect()
                        },
                        onReconnect = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onReconnect()
                        },
                        onBatchSync = onBatchSync,
                        onScanQr = launchQrScan,
                        onOpenPairDialog = onEditPcIp,
                        onUnpair = { showUnpairConfirm = true },
                        onOpenClipboard = { onSelectTab(AppTab.CLIPBOARD) },
                        onQuickCopyClip = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onClipTap(it)
                        },
                        onOpenFiles = { onSelectTab(AppTab.FILES) },
                        onOpenSettings = { onSelectTab(AppTab.SETTINGS) },
                        onOpenConnLog = { onSetSettingsSubPage(SettingsSubPage.CONNLOG) }
                    )
                    AppTab.CLIPBOARD -> ClipboardScreen(
                        enableBlur = enableBlur,
                        isDark = isDark,
                        bottomInnerPadding = bottomInnerPadding,
                        items = clipItems,
                        online = connState.isOnline,
                        query = clipQuery,
                        onQueryChange = onClipQueryChange,
                        filter = clipFilter,
                        onFilterChange = onClipFilterChange,
                        isRefreshing = clipRefreshing,
                        onRefresh = onClipRefresh,
                        loadThumbBytes = loadThumbBytes,
                        thumbDir = thumbDir,
                        onItemTap = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onClipTap(it)
                        },
                        onDownload = onClipDownload,
                        onCopy = onClipCopy,
                        onTogglePin = onClipPin,
                        onDelete = onClipDelete
                    )
                    AppTab.FILES -> FilesScreen(
                        enableBlur = enableBlur,
                        bottomInnerPadding = bottomInnerPadding,
                        online = connState.isOnline,
                        currentPath = currentPath,
                        drives = drives,
                        entries = fsEntries,
                        errorText = fsError,
                        isRefreshing = fsRefreshing,
                        onNavigate = onFsNavigate,
                        onGoUp = onFsGoUp,
                        onRefresh = onFsRefresh,
                        onReconnect = onReconnect,
                        onDownload = onFsDownload,
                        onUploadClick = onFsUploadClick,
                        onMkdirClick = { showMkdir = true }
                    )
                    AppTab.SETTINGS -> SettingsScreen(
                        enableBlur = enableBlur,
                        bottomInnerPadding = bottomInnerPadding,
                        pcIp = pcIp,
                        a11yEnabled = a11yEnabled,
                        a11yReady = a11yReady,
                        overlayReady = overlayReady,
                        catchupEnabled = catchupEnabled,
                        onToggleA11y = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleA11y(it)
                        },
                        onToggleCatchup = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleCatchup(it)
                        },
                        onOpenA11ySettings = onOpenA11ySettings,
                        onOpenOverlaySettings = onOpenOverlaySettings,
                        colorMode = colorMode,
                        onEditPcIp = onEditPcIp,
                        onUnpair = { showUnpairConfirm = true },
                        onRequestPermissions = onRequestPermissions,
                        onOpenThemeSettings = { onSetSettingsSubPage(SettingsSubPage.THEME) },
                        onOpenAbout = { onSetSettingsSubPage(SettingsSubPage.ABOUT) },
                        onWidgetHint = onWidgetHint,
                        onOpenConnLog = { onSetSettingsSubPage(SettingsSubPage.CONNLOG) },
                        onOpenDiagnostics = { onSetSettingsSubPage(SettingsSubPage.DIAGNOSTICS) },
                        onOpenBackup = { onSetSettingsSubPage(SettingsSubPage.BACKUP) }
                    )
                }
            }

            // Bottom Navigation Bar fades smoothly instead of snapping out during subpage transitions
            AnimatedVisibility(
                visible = !inSubPage,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(120)),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                if (floatingNavBar) {
                    FloatingNavigationBar {
                        navTabs.forEach { tab ->
                            val selected = selectedTab == tab
                            val (idleIcon, activeIcon) = navIcons.getValue(tab)
                            FloatingNavigationBarItem(
                                selected = selected,
                                onClick = {
                                    if (!selected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectTab(tab)
                                    }
                                },
                                icon = if (selected) activeIcon else idleIcon,
                                label = tab.label
                            )
                        }
                    }
                } else {
                    NavigationBar {
                        navTabs.forEach { tab ->
                            val selected = selectedTab == tab
                            val (idleIcon, activeIcon) = navIcons.getValue(tab)
                            NavigationBarItem(
                                selected = selected,
                                onClick = {
                                    if (!selected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectTab(tab)
                                    }
                                },
                                icon = if (selected) activeIcon else idleIcon,
                                label = tab.label
                            )
                        }
                    }
                }
            }

            // Subpages slide in cleanly full-bleed from the right (disable default SizeTransform 0x0 clip pop)
            AnimatedContent(
                targetState = settingsSubPage,
                modifier = Modifier.fillMaxSize(),
                transitionSpec = {
                    val transform = if (targetState != SettingsSubPage.NONE) {
                        slideInHorizontally(
                            animationSpec = tween(240, easing = FastOutSlowInEasing),
                            initialOffsetX = { it }
                        ) togetherWith fadeOut(tween(180))
                    } else {
                        fadeIn(tween(140)) togetherWith slideOutHorizontally(
                            animationSpec = tween(210, easing = FastOutSlowInEasing),
                            targetOffsetX = { it }
                        )
                    }
                    transform.using(null)
                },
                label = "miuix_subpage_slide"
            ) { sub ->
                when (sub) {
                    SettingsSubPage.THEME -> ThemeSettingsScreen(
                        colorMode = colorMode,
                        onColorModeChange = onColorModeChange,
                        enableMonet = enableMonet,
                        onEnableMonetChange = onEnableMonetChange,
                        enableBlur = enableBlur,
                        onEnableBlurChange = onEnableBlurChange,
                        floatingNavBar = floatingNavBar,
                        onFloatingNavBarChange = onFloatingNavBarChange,
                        onBack = { onSetSettingsSubPage(SettingsSubPage.NONE) }
                    )
                    SettingsSubPage.CONNLOG -> ConnLogScreen(
                        enableBlur = enableBlur,
                        isDark = isDark,
                        onBack = { onSetSettingsSubPage(SettingsSubPage.NONE) }
                    )
                    SettingsSubPage.DIAGNOSTICS -> DiagnosticsScreen(
                        enableBlur = enableBlur,
                        isDark = isDark,
                        pcIp = pcIp,
                        onBack = { onSetSettingsSubPage(SettingsSubPage.NONE) }
                    )
                    SettingsSubPage.BACKUP -> BackupScreen(
                        enableBlur = enableBlur,
                        isDark = isDark,
                        online = connState.isOnline,
                        pcIp = pcIp,
                        onBack = { onSetSettingsSubPage(SettingsSubPage.NONE) }
                    )
                    SettingsSubPage.ABOUT -> AboutScreen(
                        enableBlur = enableBlur,
                        deviceId = deviceId,
                        fingerprint = fingerprint,
                        onBack = { onSetSettingsSubPage(SettingsSubPage.NONE) }
                    )
                    SettingsSubPage.NONE -> Unit
                }
            }
        }

        // Transfer Progress Dialog (WindowDialog renders in its own window above all Scaffolds)
        transferProgress?.let { tp ->
            WindowDialog(
                show = true,
                title = tp.title,
                onDismissRequest = {}
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(tp.fileName, fontSize = 14.sp, maxLines = 1, color = MiuixTheme.colorScheme.onSurface)
                    if (tp.indeterminate) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(
                            progress = tp.progress.coerceIn(0f, 1f),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text(tp.detail, fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        }

        // New Folder Dialog
        val folderNameState = rememberTextFieldState()
        WindowDialog(
            show = showMkdir,
            title = "新建文件夹",
            onDismissRequest = { showMkdir = false }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    state = folderNameState,
                    label = "文件夹名称",
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(2.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(
                        text = "取消",
                        onClick = { showMkdir = false },
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        text = "创建",
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            val trimmed = folderNameState.text.toString().trim()
                            folderNameState.clearText()
                            showMkdir = false
                            if (trimmed.isNotEmpty()) onFsMkdir(trimmed)
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Pair / Reconnect Dialog
        val ipState = rememberTextFieldState(initialText = pcIp)
        val codeState = rememberTextFieldState()
        var fpPrefixInput by remember(showPairDialog) { mutableStateOf("") }
        LaunchedEffect(pcIp, showPairDialog) {
            if (showPairDialog) {
                ipState.setTextAndPlaceCursorAtEnd(pcIp)
                codeState.clearText()
            }
        }
        WindowDialog(
            show = showPairDialog,
            title = "电脑 IP 与重新配对",
            summary = "可扫码自动配对，或手动填写 IP 与 6 位配对码",
            onDismissRequest = onDismissPairDialog
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        text = "扫码配对",
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = launchQrScan,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        text = "粘贴链接",
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            val parsed = PairUriParser.parse(clipText)
                            if (parsed == null) {
                                Toast.makeText(context, "剪贴板中没有有效的配对链接", Toast.LENGTH_SHORT).show()
                            } else {
                                ipState.setTextAndPlaceCursorAtEnd(parsed.ip)
                                codeState.setTextAndPlaceCursorAtEnd(parsed.code.take(6))
                                fpPrefixInput = parsed.fingerprintPrefix
                                Toast.makeText(context, "已填入 IP 与配对码", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
                TextField(
                    state = ipState,
                    label = "电脑 IP（如 192.168.43.100）",
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier = Modifier.fillMaxWidth()
                )
                TextField(
                    state = codeState,
                    inputTransformation = InputTransformation.maxLengthTrim(6),
                    label = "6 位一次性配对码（可选）",
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(2.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(
                        text = "取消",
                        onClick = onDismissPairDialog,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        text = if (codeState.text.toString().trim().length == 6) "配对并连接" else "保存并重连",
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = {
                            val ip = ipState.text.toString().trim()
                            val code = codeState.text.toString().trim()
                            if (code.length == 6) {
                                onPair(ip, code, fpPrefixInput, onDismissPairDialog)
                            } else {
                                onSaveIpAndReconnect(ip)
                                onDismissPairDialog()
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Unpair Confirmation Dialog
        WindowDialog(
            show = showUnpairConfirm,
            title = "解除电脑配对？",
            summary = "将清除本地保存的电脑证书并停止后台同步，之后需要重新扫码或输入配对码连接",
            onDismissRequest = { showUnpairConfirm = false }
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(
                    text = "取消",
                    onClick = { showUnpairConfirm = false },
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    text = "确认解除",
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = {
                        showUnpairConfirm = false
                        onUnpair()
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
