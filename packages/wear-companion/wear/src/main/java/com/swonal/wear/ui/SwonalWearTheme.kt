package com.swonal.wear.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text

object SwonalWearColors {
    val Background = Color(0xFF000000)
    val Surface = Color(0xFF111824)
    val SurfaceElevated = Color(0xFF1A2332)
    val SurfaceGlassTop = Color(0xFF182233)
    val SurfaceGlassBottom = Color(0xFF0B1019)
    val BorderSubtle = Color(0xFF283548)
    val CyanAccent = Color(0xFF00F0FF)
    val CyanDeep = Color(0xFF06B6D4)
    val Emerald = Color(0xFF10B981)
    val Amber = Color(0xFFF59E0B)
    val DangerRed = Color(0xFFEF4444)
    val DangerDark = Color(0xFFB91C1C)
    val DangerRim = Color(0xFFFCA5A5)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextMuted = Color(0xFF94A3B8)
}

private val WearColorPalette = Colors(
    primary = SwonalWearColors.CyanAccent,
    primaryVariant = Color(0xFF0891B2),
    secondary = SwonalWearColors.Emerald,
    secondaryVariant = Color(0xFF059669),
    background = SwonalWearColors.Background,
    surface = SwonalWearColors.Surface,
    error = SwonalWearColors.DangerRed,
    onPrimary = Color(0xFF020617),
    onSecondary = Color(0xFF020617),
    onBackground = SwonalWearColors.TextPrimary,
    onSurface = SwonalWearColors.TextPrimary,
    onSurfaceVariant = SwonalWearColors.TextMuted,
    onError = Color.White
)

@Composable
fun SwonalWearTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors = WearColorPalette,
        content = content
    )
}

/**
 * OLED-friendly atmospheric radial glow fading into pure black at the watch bezel.
 */
@Composable
fun SwonalWatchBackdrop(
    glowColor: Color,
    glowAlpha: Float = 0.16f,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SwonalWearColors.Background)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        glowColor.copy(alpha = glowAlpha),
                        glowColor.copy(alpha = glowAlpha * 0.35f),
                        Color.Transparent
                    ),
                    center = Offset(size.width * 0.5f, size.height * 0.38f),
                    radius = size.minDimension * 0.58f
                )
            )
        }
        content()
    }
}

/** Minimalist ECG pulse emblem for Swonal Watch headers. */
@Composable
fun SwonalPulseGlyph(
    color: Color = SwonalWearColors.CyanAccent,
    modifier: Modifier = Modifier.size(width = 24.dp, height = 14.dp)
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val midY = h * 0.55f
        val path = Path().apply {
            moveTo(0f, midY)
            lineTo(w * 0.25f, midY)
            lineTo(w * 0.38f, h * 0.14f)
            lineTo(w * 0.54f, h * 0.90f)
            lineTo(w * 0.68f, h * 0.35f)
            lineTo(w * 0.78f, midY)
            lineTo(w, midY)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/**
 * Hardware Safety Invariant: High-contrast, round-bezel-safe emergency WEIGHT OFF pill
 * pinned cleanly into the bottom chin across all screens whenever resistance is engaged.
 */
@Composable
fun EmergencyWeightOffOverlay(
    weightEnabled: Boolean,
    appliedLb: Int,
    errorMessage: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        SwonalWearColors.Background.copy(alpha = 0.92f),
                        SwonalWearColors.Background
                    )
                )
            )
            .padding(start = 34.dp, end = 34.dp, top = 6.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (errorMessage != null) {
            Text(
                text = errorMessage,
                color = SwonalWearColors.Amber,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(bottom = 3.dp)
                    .background(SwonalWearColors.Surface, RoundedCornerShape(8.dp))
                    .border(0.75.dp, SwonalWearColors.Amber.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 6.dp, vertical = 1.dp)
            )
        }
        if (weightEnabled) {
            val pillShape = RoundedCornerShape(999.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .clip(pillShape)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(SwonalWearColors.DangerRed, SwonalWearColors.DangerDark)
                        )
                    )
                    .border(1.dp, SwonalWearColors.DangerRim.copy(alpha = 0.65f), pillShape)
                    .clickable(onClick = onClick),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "WEIGHT OFF · $appliedLb lb",
                    color = Color.White,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.4.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
