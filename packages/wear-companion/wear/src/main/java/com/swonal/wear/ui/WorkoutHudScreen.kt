package com.swonal.wear.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.swonal.wear.health.WearWorkoutPhase
import com.swonal.wear.service.SwonalWearUiSnapshot
import com.swonal.wear.shared.HeartRateZones
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun WorkoutHudScreen(
    uiState: SwonalWearUiSnapshot,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onEndWorkout: () -> Unit
) {
    val listState = rememberScalingLazyListState()
    val zones = remember(uiState.config.maxHrBpm) { HeartRateZones.fromMaxHr(uiState.config.maxHrBpm) }
    val liveBpm = uiState.exercise.liveBpm
    val activeZone = liveBpm?.let { zones.zone(it) }
    val zoneColor = activeZone?.let { Color(HeartRateZones.zoneColorArgb(it)) } ?: SwonalWearColors.CyanAccent
    val hrFraction = if (liveBpm != null) {
        ((liveBpm - 50f) / (uiState.config.maxHrBpm - 50f).coerceAtLeast(60f)).coerceIn(0.06f, 1f)
    } else {
        0f
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val restRemainingSec = uiState.kiosk.restTimerEndsAt?.let { endAt ->
        ((endAt - nowMs) / 1000L).coerceAtLeast(0L)
    }?.takeIf { it > 0L }

    SwonalWatchBackdrop(glowColor = zoneColor, glowAlpha = if (liveBpm != null) 0.22f else 0.10f) {
        // Curved bezel-hugging Heart-Rate Zone arc gauge
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 4.dp.toPx()
            val inset = 6.dp.toPx()
            val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
            val topLeft = Offset(inset, inset)
            val startAngle = 148f
            val totalSweep = 244f

            // Background track
            drawArc(
                color = Color(0xFF1E293B),
                startAngle = startAngle,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
            // Active HR progress arc
            if (hrFraction > 0f) {
                drawArc(
                    color = zoneColor,
                    startAngle = startAngle,
                    sweepAngle = totalSweep * hrFraction,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }

        Scaffold(
            timeText = { TimeText() },
            positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
        ) {
            ScalingLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(
                    top = 24.dp,
                    bottom = if (uiState.kiosk.weightEnabled) 66.dp else 30.dp,
                    start = 16.dp,
                    end = 16.dp
                ),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Live Heart Rate + Zone Pill
                item {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = liveBpm?.let { "♥ $it" } ?: "♥ --",
                                color = if (liveBpm != null) zoneColor else SwonalWearColors.TextMuted,
                                style = TextStyle(
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontFeatureSettings = "tnum"
                                )
                            )
                            if (liveBpm != null) {
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "BPM",
                                    color = SwonalWearColors.TextMuted,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(bottom = 5.dp)
                                )
                            }
                        }

                        val zoneLabel = if (activeZone != null) {
                            "Z$activeZone · ${HeartRateZones.zoneName(activeZone).uppercase(Locale.US)}"
                        } else {
                            uiState.exercise.hrAvailability
                        }
                        Box(
                            modifier = Modifier
                                .background(zoneColor.copy(alpha = 0.18f), RoundedCornerShape(999.dp))
                                .border(0.75.dp, zoneColor.copy(alpha = 0.50f), RoundedCornerShape(999.dp))
                                .padding(horizontal = 9.dp, vertical = 1.5.dp)
                        ) {
                            Text(
                                text = zoneLabel,
                                color = zoneColor,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.5.sp
                            )
                        }
                    }
                }

                // Current Exercise & Rest Timer
                item {
                    val title = uiState.kiosk.activeExerciseName ?: "Strength Training"
                    Text(
                        text = title,
                        color = SwonalWearColors.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                    if (restRemainingSec != null) {
                        Text(
                            text = "REST ${formatDurationSec(restRemainingSec)}",
                            color = SwonalWearColors.Amber,
                            style = TextStyle(
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum"
                            )
                        )
                    }
                }

                // Dark Glass Metric Card: Live Weight | Reps | Calories
                item {
                    val cardShape = RoundedCornerShape(14.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(SwonalWearColors.SurfaceGlassTop, SwonalWearColors.SurfaceGlassBottom)
                                ),
                                cardShape
                            )
                            .border(0.75.dp, SwonalWearColors.BorderSubtle, cardShape)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val displayLb = if (uiState.kiosk.weightEnabled) {
                            uiState.kiosk.appliedResistanceLb
                        } else {
                            uiState.kiosk.targetWeightLb
                        }
                        MetricCell(
                            label = if (uiState.kiosk.weightEnabled) "LIVE LB" else "TARGET",
                            value = "${displayLb.toInt()}",
                            accent = if (uiState.kiosk.weightEnabled) SwonalWearColors.CyanAccent else SwonalWearColors.TextPrimary
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(22.dp)
                                .background(SwonalWearColors.BorderSubtle)
                        )
                        MetricCell(
                            label = "REPS",
                            value = "${uiState.kiosk.repCount}",
                            accent = SwonalWearColors.TextPrimary
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(22.dp)
                                .background(SwonalWearColors.BorderSubtle)
                        )
                        MetricCell(
                            label = "KCAL",
                            value = "${uiState.exercise.totalCaloriesKcal.toInt()}",
                            accent = SwonalWearColors.Emerald
                        )
                    }
                }

                item {
                    val baseDurationMs = uiState.exercise.activeDurationMs
                    val liveTickMs = if (uiState.exercise.phase == WearWorkoutPhase.ACTIVE &&
                        uiState.exercise.durationUpdatedEpochMs > 0L
                    ) {
                        (nowMs - uiState.exercise.durationUpdatedEpochMs).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    val elapsedSec = ((baseDurationMs + liveTickMs) / 1000L).coerceAtLeast(0L)
                    Text(
                        text = "Elapsed ${formatDurationSec(elapsedSec)}",
                        color = SwonalWearColors.TextMuted,
                        style = TextStyle(fontSize = 10.sp, fontFeatureSettings = "tnum")
                    )
                }

                // Pause / Resume Control
                item {
                    Spacer(modifier = Modifier.height(2.dp))
                    val isPaused = uiState.exercise.phase == WearWorkoutPhase.PAUSED
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { if (isPaused) onResume() else onPause() },
                        colors = ChipDefaults.secondaryChipColors(
                            backgroundColor = SwonalWearColors.SurfaceElevated
                        ),
                        label = {
                            Text(if (isPaused) "Resume Workout" else "Pause Workout")
                        }
                    )
                }

                // End Workout Control
                item {
                    Chip(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onEndWorkout,
                        colors = ChipDefaults.chipColors(
                            backgroundColor = SwonalWearColors.DangerDark.copy(alpha = 0.28f),
                            contentColor = SwonalWearColors.DangerRim
                        ),
                        label = {
                            Text(
                                text = "End & Save Workout",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String, accent: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            color = accent,
            style = TextStyle(
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFeatureSettings = "tnum"
            )
        )
        Text(
            text = label,
            color = SwonalWearColors.TextMuted,
            fontSize = 8.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp
        )
    }
}

private fun formatDurationSec(totalSec: Long): String {
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}
