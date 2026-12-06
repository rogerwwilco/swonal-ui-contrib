package com.swonal.wear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import com.swonal.wear.shared.CompletedWorkoutPayload
import com.swonal.wear.shared.HeartRateZones
import java.util.Locale

@Composable
fun SummaryScreen(
    workout: CompletedWorkoutPayload?,
    pendingSyncCount: Int,
    onDone: () -> Unit
) {
    val listState = rememberScalingLazyListState()

    SwonalWatchBackdrop(glowColor = SwonalWearColors.Emerald, glowAlpha = 0.16f) {
        Scaffold(
            timeText = { TimeText() },
            positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
        ) {
            ScalingLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                autoCentering = null,
                contentPadding = PaddingValues(top = 26.dp, bottom = 32.dp, start = 14.dp, end = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                item {
                    Text(
                        text = "✓ Workout Saved",
                        color = SwonalWearColors.Emerald,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }

                if (workout == null) {
                    item {
                        Text(
                            text = "No completed workout yet.",
                            color = SwonalWearColors.TextMuted,
                            fontSize = 11.5.sp
                        )
                    }
                } else {
                    val durationSec = ((workout.endedAtEpochMs - workout.startedAtEpochMs) / 1000L).coerceAtLeast(1L)
                    val durationStr = String.format(Locale.US, "%d:%02d", durationSec / 60L, durationSec % 60L)

                    item {
                        Text(
                            text = workout.title,
                            color = SwonalWearColors.TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }

                    // 2x2 Dark Glass Stat Grid
                    item {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                SummaryStatTile(
                                    label = "DURATION",
                                    value = durationStr,
                                    accent = SwonalWearColors.TextPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                SummaryStatTile(
                                    label = "CALORIES",
                                    value = "${workout.totalCaloriesKcal.toInt()} kcal",
                                    accent = SwonalWearColors.Emerald,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                val hrText = if (workout.averageBpm != null) {
                                    "${workout.averageBpm}/${workout.peakBpm ?: workout.averageBpm}"
                                } else {
                                    "--"
                                }
                                SummaryStatTile(
                                    label = "AVG/PEAK HR",
                                    value = hrText,
                                    accent = SwonalWearColors.CyanAccent,
                                    modifier = Modifier.weight(1f)
                                )
                                val volText = if (workout.totalReps > 0) {
                                    "${workout.totalReps}r · ${workout.totalVolumeLb.toInt()}lb"
                                } else {
                                    "--"
                                }
                                SummaryStatTile(
                                    label = "REPS · VOL",
                                    value = volText,
                                    accent = SwonalWearColors.Amber,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    // 5-Zone HR Breakdown Bar (when zone time was recorded)
                    val totalZoneMs = workout.zoneMs.sum()
                    if (totalZoneMs > 0L && workout.zoneMs.size == 5) {
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(SwonalWearColors.Surface),
                                horizontalArrangement = Arrangement.spacedBy(1.5.dp)
                            ) {
                                workout.zoneMs.forEachIndexed { idx, ms ->
                                    if (ms > 0L) {
                                        Box(
                                            modifier = Modifier
                                                .weight(ms.toFloat() / totalZoneMs.toFloat())
                                                .height(7.dp)
                                                .background(Color(HeartRateZones.zoneColorArgb(idx + 1)))
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Google Health Connect Sync Pill
                    item {
                        val synced = pendingSyncCount == 0
                        val badgeColor = if (synced) SwonalWearColors.Emerald else SwonalWearColors.Amber
                        val syncStatus = if (synced) {
                            "✓ Synced to Health Connect"
                        } else {
                            "Queued for Health Connect ($pendingSyncCount)"
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(badgeColor.copy(alpha = 0.14f))
                                .border(0.75.dp, badgeColor.copy(alpha = 0.42f), RoundedCornerShape(999.dp))
                                .padding(horizontal = 9.dp, vertical = 2.5.dp)
                        ) {
                            Text(
                                text = syncStatus,
                                color = badgeColor,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                item {
                    Spacer(modifier = Modifier.height(2.dp))
                    val doneShape = RoundedCornerShape(999.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .clip(doneShape)
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(SwonalWearColors.CyanAccent, SwonalWearColors.CyanDeep)
                                )
                            )
                            .clickable(onClick = onDone),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Done",
                            color = Color(0xFF020617),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryStatTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .background(
                Brush.verticalGradient(
                    colors = listOf(SwonalWearColors.SurfaceGlassTop, SwonalWearColors.SurfaceGlassBottom)
                ),
                shape
            )
            .border(0.75.dp, SwonalWearColors.BorderSubtle, shape)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = value,
            color = accent,
            style = TextStyle(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum"
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = label,
            color = SwonalWearColors.TextMuted,
            fontSize = 7.5.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.3.sp,
            maxLines = 1
        )
    }
}
