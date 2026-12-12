package com.memcplay.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The same colours as the iPhone app. */
object Palette {
    val background = Color(0xFF0A0A12)
    val surface = Color(0xFF1A1A26)
    val surfaceHighlight = Color(0xFF29293B)
    val accent = Color(0xFFFF613D)
    val accentSecondary = Color(0xFF9457FF)
    val textSecondary = Color.White.copy(alpha = 0.6f)

    val gradient: Brush
        get() = Brush.linearGradient(listOf(accent, accentSecondary), start = Offset.Zero, end = Offset.Infinite)
}

@Composable
fun MemcTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Palette.accent,
            onPrimary = Color.White,
            secondary = Palette.accentSecondary,
            background = Palette.background,
            surface = Palette.surface,
            surfaceVariant = Palette.surfaceHighlight,
            surfaceContainer = Palette.surface,
            surfaceContainerHigh = Palette.surfaceHighlight,
            surfaceContainerHighest = Palette.surfaceHighlight,
            onSurface = Color.White,
            onSurfaceVariant = Palette.textSecondary,
            onBackground = Color.White,
        ),
        content = content,
    )
}

/** The rounded gradient square with a play triangle (the app's logo). */
@Composable
fun AppLogo(size: Dp = 54.dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.26f)).background(Palette.gradient),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 0.6f))
    }
}
