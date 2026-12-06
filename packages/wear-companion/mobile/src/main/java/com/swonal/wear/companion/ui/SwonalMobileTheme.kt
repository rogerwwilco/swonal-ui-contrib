package com.swonal.wear.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object SwonalMobileColors {
    val Canvas = Color(0xFF070A10)
    val CardTop = Color(0xFF141C2B)
    val CardBottom = Color(0xFF0B101A)
    val NavBar = Color(0xFF0A0F18)
    val FieldBg = Color(0xFF0D1420)
    val Border = Color(0xFF253247)
    val Cyan = Color(0xFF00F0FF)
    val Magenta = Color(0xFFFF007F)
    val Emerald = Color(0xFF10B981)
    val Amber = Color(0xFFF59E0B)
    val DangerRed = Color(0xFFEF4444)
    val DangerDark = Color(0xFFB91C1C)
    val DangerRim = Color(0xFFFCA5A5)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextMuted = Color(0xFF94A3B8)
}

val SwonalMobileDarkScheme = darkColorScheme(
    primary = SwonalMobileColors.Cyan,
    onPrimary = Color(0xFF020617),
    secondary = SwonalMobileColors.Magenta,
    onSecondary = Color.White,
    background = SwonalMobileColors.Canvas,
    onBackground = SwonalMobileColors.TextPrimary,
    surface = SwonalMobileColors.CardBottom,
    onSurface = SwonalMobileColors.TextPrimary,
    surfaceVariant = SwonalMobileColors.FieldBg,
    onSurfaceVariant = SwonalMobileColors.TextMuted,
    outline = SwonalMobileColors.Border
)

@Composable
fun SwonalAtmosphericBox(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SwonalMobileColors.Canvas)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        SwonalMobileColors.Magenta.copy(alpha = 0.16f),
                        Color.Transparent
                    ),
                    center = Offset(size.width * 0.92f, size.height * 0.06f),
                    radius = size.width * 0.78f
                )
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        SwonalMobileColors.Cyan.copy(alpha = 0.10f),
                        Color.Transparent
                    ),
                    center = Offset(size.width * 0.08f, size.height * 0.88f),
                    radius = size.width * 0.72f
                )
            )
        }
        content()
    }
}

@Composable
fun SwonalGlassCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(SwonalMobileColors.CardTop, SwonalMobileColors.CardBottom)
                )
            )
            .border(1.dp, SwonalMobileColors.Border, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
fun StatusPill(
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(color.copy(alpha = 0.14f))
            .border(0.75.dp, color.copy(alpha = 0.45f), shape)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
fun SwonalMobilePulseGlyph(modifier: Modifier = Modifier.size(width = 24.dp, height = 14.dp)) {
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
            color = SwonalMobileColors.Cyan,
            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/**
 * Hardware Safety Invariant: Pinned, unobstructed emergency WEIGHT OFF banner shown across ALL
 * tabs whenever Kiosk resistance is engaged.
 */
@Composable
fun MobileEmergencyWeightOffBar(
    appliedLb: Double,
    errorMessage: String?,
    onEmergencyWeightOff: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(SwonalMobileColors.Canvas.copy(alpha = 0.95f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (errorMessage != null) {
            Text(
                text = errorMessage,
                color = SwonalMobileColors.Amber,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold
            )
        }
        val shape = RoundedCornerShape(14.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(shape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(SwonalMobileColors.DangerRed, SwonalMobileColors.DangerDark)
                    )
                )
                .border(1.dp, SwonalMobileColors.DangerRim.copy(alpha = 0.7f), shape)
                .clickable(onClick = onEmergencyWeightOff),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "EMERGENCY WEIGHT OFF · ${appliedLb.toInt()} LB",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.8.sp
            )
        }
    }
}
