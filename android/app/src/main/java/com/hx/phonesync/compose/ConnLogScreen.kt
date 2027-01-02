package com.hx.phonesync.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hx.phonesync.DebugLog
import com.hx.phonesync.sync.ConnLogFormat
import com.hx.phonesync.sync.ConnectionStateStore
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/** Settings sub-page: the last connection events, so a silent disconnect can be dated without adb. */
@Composable
fun ConnLogScreen(
    enableBlur: Boolean,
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

    Scaffold(
        topBar = {
            GlassTopAppBar(
                expandable = true,
                backdrop = backdrop,
                progressiveBlur = enableBlur,
                title = "连接记录",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = colors.onSurface)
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
                    .padding(horizontal = 12.dp),
                contentPadding = innerPadding,
                overscrollEffect = null,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = summary ?: "暂无连接记录",
                                fontSize = 16.sp,
                                color = colors.onSurface
                            )
                            Text(
                                text = "最近与电脑的连接情况",
                                fontSize = 12.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
                if (entries.isEmpty()) {
                    item {
                        Text(
                            text = "暂无更多记录",
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                    }
                } else {
                    items(entries) { e ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                Text(text = e.text, fontSize = 14.sp, color = colors.onSurface)
                                Text(text = e.time, fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
                            }
                        }
                    }
                }
                item { Box(modifier = Modifier.padding(bottom = 24.dp)) }
            }
        }
    }
}
