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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListAnchorType
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import com.swonal.wear.net.DiscoveredKiosk
import com.swonal.wear.service.SwonalWearUiSnapshot
import com.swonal.wear.shared.KioskConnectionStatus

@Composable
fun HomeScreen(
    uiState: SwonalWearUiSnapshot,
    discoveredKiosks: List<DiscoveredKiosk>,
    onConnectDiscovered: (DiscoveredKiosk) -> Unit,
    onStartWorkout: () -> Unit,
    onOpenSummary: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val statusColor = when (uiState.kiosk.connectionStatus) {
        KioskConnectionStatus.CONNECTED -> SwonalWearColors.Emerald
        KioskConnectionStatus.CONNECTING -> SwonalWearColors.Amber
        KioskConnectionStatus.AUTH_REQUIRED, KioskConnectionStatus.ERROR -> SwonalWearColors.DangerRed
        KioskConnectionStatus.DISCONNECTED -> SwonalWearColors.TextMuted
    }

    SwonalWatchBackdrop(glowColor = SwonalWearColors.CyanAccent, glowAlpha = 0.14f) {
        Scaffold(
            timeText = { TimeText() },
            vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
            positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
        ) {
            ScalingLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                anchorType = ScalingLazyListAnchorType.ItemStart,
                autoCentering = null,
                contentPadding = PaddingValues(
                    top = 26.dp,
                    bottom = if (uiState.kiosk.weightEnabled) 66.dp else 32.dp,
                    start = 12.dp,
                    end = 12.dp
                ),
                verticalArrangement = Arrangement.spacedBy(7.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Compact top connection pill (replaces wasted centered logo space)
                item {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(statusColor.copy(alpha = 0.14f))
                            .border(0.75.dp, statusColor.copy(alpha = 0.42f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 9.dp, vertical = 2.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        SwonalPulseGlyph(
                            color = SwonalWearColors.CyanAccent,
                            modifier = Modifier.size(width = 16.dp, height = 10.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = uiState.kiosk.statusMessage,
                            color = statusColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Primary Gradient CTA right in the widest center sweet spot of the watch face
                item {
                    val ctaShape = RoundedCornerShape(24.dp)
                    val subtitle = when {
                        !uiState.kiosk.activeExerciseName.isNullOrBlank() ->
                            "Ready · ${uiState.kiosk.activeExerciseName}"
                        uiState.kiosk.connectionStatus == KioskConnectionStatus.CONNECTED ->
                            "Kiosk synced · Live HR"
                        else ->
                            "Track HR & Google Health"
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(ctaShape)
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(SwonalWearColors.CyanAccent, SwonalWearColors.CyanDeep)
                                )
                            )
                            .border(1.dp, Color.White.copy(alpha = 0.35f), ctaShape)
                            .clickable(onClick = onStartWorkout)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Column {
                            Text(
                                text = "▶  Start Workout",
                                color = Color(0xFF020617),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1
                            )
                            Text(
                                text = subtitle,
                                color = Color(0xFF082F49),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // Quick-connect cards for LAN-discovered Swonal Kiosks
                if (!uiState.config.isConfigured() && discoveredKiosks.isNotEmpty()) {
                    items(discoveredKiosks) { kiosk ->
                        GlassActionCard(
                            title = "Connect ${kiosk.serviceName}",
                            subtitle = "${kiosk.hostAddress}:${kiosk.port}",
                            accentColor = SwonalWearColors.CyanAccent,
                            onClick = { onConnectDiscovered(kiosk) }
                        )
                    }
                }

                // Immediately visible Last Workout summary card with real stats
                val last = uiState.lastCompletedWorkout
                if (last != null) {
                    item {
                        val mins = (((last.endedAtEpochMs - last.startedAtEpochMs) / 60_000L).coerceAtLeast(1L))
                        val statsLine = buildString {
                            append("${mins}m")
                            if (last.averageBpm != null) append(" · ♥ ${last.averageBpm}")
                            if (last.totalCaloriesKcal > 0) append(" · ${last.totalCaloriesKcal.toInt()} kcal")
                        }
                        val syncBadge = if (uiState.pendingSyncCount > 0) "Pending" else "✓ Synced"
                        GlassActionCard(
                            title = last.title.removePrefix("Swonal — "),
                            subtitle = "$statsLine · $syncBadge",
                            accentColor = if (uiState.pendingSyncCount > 0) SwonalWearColors.Amber else SwonalWearColors.Emerald,
                            onClick = onOpenSummary
                        )
                    }
                }

                item {
                    GlassActionCard(
                        title = "Kiosk & HR Settings",
                        subtitle = if (uiState.config.isConfigured()) "Max HR ${uiState.config.maxHrBpm} BPM" else "Connect Kiosk",
                        accentColor = SwonalWearColors.TextMuted,
                        onClick = onOpenSettings
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassActionCard(
    title: String,
    subtitle: String,
    accentColor: Color,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(SwonalWearColors.SurfaceGlassTop, SwonalWearColors.SurfaceGlassBottom)
                )
            )
            .border(0.75.dp, SwonalWearColors.BorderSubtle, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Column {
            Text(
                text = title,
                color = SwonalWearColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                color = accentColor,
                fontSize = 9.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Start
            )
        }
    }
}
