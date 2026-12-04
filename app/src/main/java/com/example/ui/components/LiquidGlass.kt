package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun LiquidGlassBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val isDark = isSystemInDarkTheme()
    val transition = rememberInfiniteTransition(label = "liquid_orbs")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 16_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "orb_phase"
    )

    val baseColor = if (isDark) Color(0xFF06101D) else Color(0xFFEAF2FA)
    val orb1Color = if (isDark) Color(0xFF0D9488).copy(alpha = 0.28f) else Color(0xFF2DD4BF).copy(alpha = 0.24f)
    val orb2Color = if (isDark) Color(0xFF2563EB).copy(alpha = 0.22f) else Color(0xFF38BDF8).copy(alpha = 0.22f)
    val orb3Color = if (isDark) Color(0xFFEA580C).copy(alpha = 0.16f) else Color(0xFFFB923C).copy(alpha = 0.14f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(baseColor)
            .drawBehind {
                val w = size.width
                val h = size.height
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(orb1Color, Color.Transparent),
                        center = Offset(w * (0.2f + 0.12f * phase), h * (0.14f + 0.06f * phase)),
                        radius = w * 0.72f
                    ),
                    radius = w * 0.72f,
                    center = Offset(w * (0.2f + 0.12f * phase), h * (0.14f + 0.06f * phase))
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(orb2Color, Color.Transparent),
                        center = Offset(w * (0.86f - 0.14f * phase), h * (0.38f - 0.08f * phase)),
                        radius = w * 0.68f
                    ),
                    radius = w * 0.68f,
                    center = Offset(w * (0.86f - 0.14f * phase), h * (0.38f - 0.08f * phase))
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(orb3Color, Color.Transparent),
                        center = Offset(w * (0.45f + 0.15f * phase), h * (0.86f - 0.08f * phase)),
                        radius = w * 0.64f
                    ),
                    radius = w * 0.64f,
                    center = Offset(w * (0.45f + 0.15f * phase), h * (0.86f - 0.08f * phase))
                )
            },
        content = content
    )
}

@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(26.dp),
    accentBorder: Color? = null,
    elevation: Dp = 6.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val isDark = isSystemInDarkTheme()

    val fillBrush = if (isDark) {
        Brush.linearGradient(
            colors = listOf(
                Color(0xFF1A2D46).copy(alpha = 0.76f),
                Color(0xFF0E1B2D).copy(alpha = 0.60f)
            )
        )
    } else {
        Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.80f),
                Color(0xFFF3F8FD).copy(alpha = 0.56f)
            )
        )
    }

    val borderBrush = if (accentBorder != null) {
        Brush.linearGradient(
            colors = listOf(
                accentBorder.copy(alpha = 0.9f),
                accentBorder.copy(alpha = 0.35f)
            )
        )
    } else if (isDark) {
        Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.28f),
                Color.White.copy(alpha = 0.07f)
            )
        )
    } else {
        Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.95f),
                Color(0xFFCBD5E1).copy(alpha = 0.45f)
            )
        )
    }

    Box(
        modifier = modifier
            .shadow(
                elevation = elevation,
                shape = shape,
                ambientColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                spotColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
            )
            .clip(shape)
            .background(fillBrush)
            .border(
                border = BorderStroke(if (accentBorder != null) 1.5.dp else 1.dp, borderBrush),
                shape = shape
            ),
        content = content
    )
}

@Composable
fun LiquidGlassPill(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(24.dp),
    tintColor: Color? = null,
    content: @Composable () -> Unit
) {
    val isDark = isSystemInDarkTheme()
    val container = tintColor ?: if (isDark) {
        Color(0xFF14253B).copy(alpha = 0.84f)
    } else {
        Color.White.copy(alpha = 0.82f)
    }
    val borderColor = if (isDark) {
        Color.White.copy(alpha = 0.20f)
    } else {
        Color.White.copy(alpha = 0.92f)
    }

    Surface(
        modifier = modifier.border(1.dp, borderColor, shape),
        shape = shape,
        color = container,
        shadowElevation = 6.dp,
        content = content
    )
}
