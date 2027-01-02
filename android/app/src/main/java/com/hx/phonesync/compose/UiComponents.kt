package com.hx.phonesync.compose

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme

object NearwavePalette {
    fun online(isDark: Boolean): Color = if (isDark) Color(0xFF30D158) else Color(0xFF1F9D4C)
    fun warning(isDark: Boolean): Color = if (isDark) Color(0xFFFF9F0A) else Color(0xFFD97706)
    fun danger(isDark: Boolean): Color = if (isDark) Color(0xFFFF453A) else Color(0xFFDC2626)
    fun info(isDark: Boolean): Color = if (isDark) Color(0xFF64D2FF) else Color(0xFF2563EB)
    fun phoneTag(isDark: Boolean): Color = if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    fun pcTag(isDark: Boolean): Color = if (isDark) Color(0xFF34D399) else Color(0xFF059669)
}

@Composable
internal fun MiuixSymbolBadge(
    symbol: VariableSymbol,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    containerColor: Color = tint.copy(alpha = 0.13f),
    iconRatio: Float = 0.54f
) {
    Box(
        modifier = modifier
            .size(size)
            .squircleClip(size * 0.28f)
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        Symbol(
            symbol = symbol,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size * iconRatio)
        )
    }
}

@Composable
internal fun MiuixIconBadge(
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Int = 36
) {
    Box(
        modifier = modifier
            .size(size.dp)
            .squircleClip((size * 0.28f).dp)
            .background(tint.copy(alpha = 0.13f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size((size * 0.54f).dp)
        )
    }
}

@Composable
internal fun PulsingStatusDot(
    color: Color,
    pulsing: Boolean,
    glow: Boolean = false,
    size: Dp = 7.dp
) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(size * 2.2f)) {
        if (pulsing) {
            val infinite = rememberInfiniteTransition(label = "status_pulse")
            val scale by infinite.animateFloat(
                initialValue = 0.85f,
                targetValue = 1.95f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1050, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart
                ),
                label = "pulse_scale"
            )
            val alpha by infinite.animateFloat(
                initialValue = 0.55f,
                targetValue = 0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1050, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart
                ),
                label = "pulse_alpha"
            )
            Box(
                modifier = Modifier
                    .size(size)
                    .scale(scale)
                    .alpha(alpha)
                    .clip(CircleShape)
                    .background(color)
            )
        } else if (glow) {
            Box(
                modifier = Modifier
                    .size(size * 1.9f)
                    .clip(CircleShape)
                    .background(color.copy(alpha = 0.24f))
            )
        }
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(color)
        )
    }
}

@Composable
internal fun SectionHeaderRow(
    title: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        SmallTitle(text = title)
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Text(
                text = actionLabel,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onAction)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
internal fun EmptyStateBlock(
    symbol: VariableSymbol,
    title: String,
    subtitle: String,
    tint: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    action: (@Composable () -> Unit)? = null
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 36.dp, horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        MiuixSymbolBadge(
            symbol = symbol,
            tint = tint,
            size = 48.dp,
            containerColor = tint.copy(alpha = 0.10f)
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface
        )
        Text(
            text = subtitle,
            fontSize = 13.sp,
            color = colors.onSurfaceVariantSummary
        )
        if (action != null) {
            Spacer(Modifier.height(6.dp))
            action()
        }
    }
}
