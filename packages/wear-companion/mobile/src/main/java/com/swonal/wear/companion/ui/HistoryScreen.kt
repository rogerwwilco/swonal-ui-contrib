package com.swonal.wear.companion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swonal.wear.shared.HeartRateZones
import com.swonal.wear.shared.SwonalPersonalRecord
import com.swonal.wear.shared.SwonalWorkoutSession

@Composable
fun HistoryScreen(
    sessions: List<SwonalWorkoutSession>,
    prs: List<SwonalPersonalRecord>,
    exerciseNamesById: Map<String, String>,
    isLoading: Boolean,
    onRefresh: () -> Unit
) {
    var subTab by remember { mutableIntStateOf(0) } // 0 = Sessions, 1 = PRs

    SwonalAtmosphericBox {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "History & PRs",
                    color = SwonalMobileColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                OutlinedButton(
                    onClick = onRefresh,
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Cyan.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = if (isLoading) "Loading…" else "Refresh",
                        color = SwonalMobileColors.Cyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // Segmented Toggle: Sessions | Personal Records
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SwonalMobileColors.FieldBg)
                    .border(1.dp, SwonalMobileColors.Border, RoundedCornerShape(14.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("Workouts (${sessions.size})", "PRs (${prs.size})").forEachIndexed { idx, label ->
                    val selected = subTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) SwonalMobileColors.Cyan else Color.Transparent)
                            .clickable { subTab = idx }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (selected) Color(0xFF020617) else SwonalMobileColors.TextMuted,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }

            if (subTab == 0) {
                if (sessions.isEmpty()) {
                    SwonalGlassCard {
                        Text(
                            text = "No completed workouts yet",
                            color = SwonalMobileColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Completed Swonal lifting sessions (including volume, sets, and 5-zone heart rate summaries) will appear here.",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 12.5.sp
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(sessions, key = { it.id }) { session ->
                            val totalReps = session.setLogs.sumOf { it.repsCompleted }
                            val dateLabel = session.startedAt.take(10).ifBlank { "Workout" }
                            SwonalGlassCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(
                                            text = dateLabel,
                                            color = SwonalMobileColors.TextPrimary,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.ExtraBold
                                        )
                                        Text(
                                            text = "${session.setLogs.size} sets · $totalReps reps",
                                            color = SwonalMobileColors.TextMuted,
                                            fontSize = 12.sp
                                        )
                                    }
                                    StatusPill(
                                        text = "${session.totalVolume.toInt()} LB",
                                        color = SwonalMobileColors.Cyan
                                    )
                                }

                                val hr = session.heartRateSummary
                                if (hr != null && hr.averageBpm > 0) {
                                    Text(
                                        text = "♥ Avg ${hr.averageBpm} BPM · Peak ${hr.peakBpm} BPM",
                                        color = SwonalMobileColors.Emerald,
                                        style = TextStyle(
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum"
                                        )
                                    )
                                    val totalZoneMs = hr.zoneMs.sum()
                                    if (totalZoneMs > 0L && hr.zoneMs.size == 5) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(8.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(SwonalMobileColors.FieldBg),
                                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            hr.zoneMs.forEachIndexed { idx, ms ->
                                                if (ms > 0L) {
                                                    Box(
                                                        modifier = Modifier
                                                            .weight(ms.toFloat() / totalZoneMs.toFloat())
                                                            .height(8.dp)
                                                            .background(Color(HeartRateZones.zoneColorArgb(idx + 1)))
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                if (prs.isEmpty()) {
                    SwonalGlassCard {
                        Text(
                            text = "No personal records yet",
                            color = SwonalMobileColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Log sets on your Swonal Kiosk to track max weight and estimated 1RM PRs.",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 12.5.sp
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(prs, key = { it.id.ifBlank { it.exerciseId } }) { pr ->
                            val title = pr.exerciseName?.takeIf { it.isNotBlank() }
                                ?: exerciseNamesById[pr.exerciseId]
                                ?: pr.exerciseId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(SwonalMobileColors.FieldBg)
                                    .border(0.75.dp, SwonalMobileColors.Border, RoundedCornerShape(14.dp))
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = title,
                                        color = SwonalMobileColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${pr.maxWeightLb.toInt()} lb × ${pr.maxReps} reps",
                                        color = SwonalMobileColors.TextMuted,
                                        fontSize = 12.sp
                                    )
                                }
                                StatusPill(
                                    text = "1RM ${pr.estimated1Rm.toInt()} LB",
                                    color = SwonalMobileColors.Emerald
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
