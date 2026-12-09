package com.swonal.wear.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swonal.wear.shared.HeartRateZones
import com.swonal.wear.shared.KioskConnectionStatus
import com.swonal.wear.shared.SwonalLiveState
import kotlinx.coroutines.delay
import java.util.Locale

private val WEIGHT_MODES = listOf(
    "standard" to "Standard",
    "spotter" to "Spotter",
    "burnout" to "Burnout",
    "eccentric" to "Eccentric",
    "chains" to "Chains",
    "smart_flex" to "Smart Flex"
)

private val ACCESSORIES = listOf("HANDLES", "BAR", "ROPE", "STRAPS")

@Composable
fun LiftScreen(
    liveState: SwonalLiveState,
    isConfigured: Boolean,
    actionFeedback: String?,
    onOpenSetup: () -> Unit,
    onReconnect: () -> Unit,
    onSwitchUser: (String) -> Unit,
    onAdjustWeight: (Double) -> Unit,
    onSelectMode: (String) -> Unit,
    onAdjustModifier: (Int) -> Unit,
    onSelectAccessory: (String) -> Unit,
    onLogSet: () -> Unit,
    onResetReps: () -> Unit,
    onFinishWorkout: () -> Unit,
    onStartRest: (Int) -> Unit,
    onSkipRest: () -> Unit
) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    val restRemainingSec = liveState.restTimerEndsAt?.let { endAt ->
        ((endAt - nowMs) / 1000L).coerceAtLeast(0L)
    }?.takeIf { it > 0L }

    SwonalAtmosphericBox {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top bar: Brand + Connection status
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SwonalMobilePulseGlyph()
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "SWONAL",
                        color = SwonalMobileColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 2.2.sp
                    )
                }
                val (connLabel, connColor) = when (liveState.connectionStatus) {
                    KioskConnectionStatus.CONNECTED ->
                        if (liveState.daemonConnected) "KIOSK LIVE" to SwonalMobileColors.Emerald
                        else "DAEMON OFFLINE" to SwonalMobileColors.Amber
                    KioskConnectionStatus.CONNECTING -> "CONNECTING" to SwonalMobileColors.Amber
                    KioskConnectionStatus.AUTH_REQUIRED -> "LOCKED" to SwonalMobileColors.DangerRed
                    KioskConnectionStatus.ERROR -> "OFFLINE" to SwonalMobileColors.DangerRed
                    KioskConnectionStatus.DISCONNECTED -> "SETUP" to SwonalMobileColors.TextMuted
                }
                val canReconnect = isConfigured && liveState.connectionStatus != KioskConnectionStatus.CONNECTED
                StatusPill(
                    text = connLabel,
                    color = connColor,
                    modifier = if (canReconnect) {
                        Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onReconnect)
                    } else {
                        Modifier
                    }
                )
            }

            if (!isConfigured) {
                SwonalGlassCard {
                    Text(
                        text = "Connect to your Tonal Kiosk",
                        color = SwonalMobileColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Pick your auto-discovered Swonal Kiosk or enter its LAN URL in the Watch & Health tab to control weights, modes, routines, and history natively.",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 13.sp,
                        lineHeight = 19.sp
                    )
                    Button(
                        onClick = onOpenSetup,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SwonalMobileColors.Magenta,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Open Kiosk Setup", fontWeight = FontWeight.ExtraBold)
                    }
                }
                return@Column
            }

            // Compact, non-obstructive connection status strip while not connected
            if (liveState.connectionStatus != KioskConnectionStatus.CONNECTED) {
                val stripColor = when (liveState.connectionStatus) {
                    KioskConnectionStatus.CONNECTING -> SwonalMobileColors.Amber
                    KioskConnectionStatus.AUTH_REQUIRED,
                    KioskConnectionStatus.ERROR -> SwonalMobileColors.DangerRed
                    else -> SwonalMobileColors.TextMuted
                }
                val stripShape = RoundedCornerShape(12.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(stripShape)
                        .background(stripColor.copy(alpha = 0.14f))
                        .border(1.dp, stripColor.copy(alpha = 0.45f), stripShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = liveState.statusMessage.ifBlank { "Connecting to Kiosk…" },
                        color = SwonalMobileColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp)
                    )
                    OutlinedButton(
                        onClick = onReconnect,
                        shape = RoundedCornerShape(10.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, stripColor.copy(alpha = 0.7f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = stripColor),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "Reconnect",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }

            // Lifter profile switcher row
            if (liveState.users.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    liveState.users.forEach { user ->
                        val active = user.id == liveState.activeUserId
                        val shape = RoundedCornerShape(999.dp)
                        Row(
                            modifier = Modifier
                                .clip(shape)
                                .background(
                                    if (active) SwonalMobileColors.Magenta.copy(alpha = 0.22f)
                                    else SwonalMobileColors.FieldBg
                                )
                                .border(
                                    1.dp,
                                    if (active) SwonalMobileColors.Magenta else SwonalMobileColors.Border,
                                    shape
                                )
                                .clickable(enabled = !liveState.weightEnabled) { onSwitchUser(user.id) }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (active) SwonalMobileColors.Magenta else SwonalMobileColors.TextMuted)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = user.name,
                                color = if (active) SwonalMobileColors.TextPrimary else SwonalMobileColors.TextMuted,
                                fontSize = 12.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }

            // Live Heart Rate Zone Banner (when Watch or BLE HR sensor is streaming)
            val hr = liveState.liveHeartRate
            if (hr != null && hr.bpm > 0) {
                val zoneColor = Color(HeartRateZones.zoneColorArgb(hr.zone))
                val hrShape = RoundedCornerShape(14.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(hrShape)
                        .background(zoneColor.copy(alpha = 0.16f))
                        .border(1.dp, zoneColor.copy(alpha = 0.55f), hrShape)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "♥ ${hr.bpm} BPM",
                            color = SwonalMobileColors.TextPrimary,
                            style = TextStyle(
                                fontSize = 17.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum"
                            )
                        )
                        if (!hr.sensorName.isNullOrBlank()) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = hr.sensorName!!,
                                color = SwonalMobileColors.TextMuted,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    StatusPill(
                        text = "Z${hr.zone} · ${hr.zoneName.uppercase(Locale.US)}",
                        color = zoneColor
                    )
                }
            }

            // Hero Load Dial + Target Weight Controls
            SwonalGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (liveState.activeSessionId != null) "ACTIVE WORKOUT" else "FREE LIFT MODE",
                            color = SwonalMobileColors.Magenta,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 1.2.sp
                        )
                        Text(
                            text = liveState.activeExerciseName ?: "Custom Lift",
                            color = SwonalMobileColors.TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "${liveState.repCount}",
                            color = SwonalMobileColors.Cyan,
                            style = TextStyle(
                                fontSize = 24.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum"
                            )
                        )
                        Text(
                            text = "REPS",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp
                        )
                    }
                }

                // Circular Load Dial matching Tonal Kiosk
                val displayLb = if (liveState.weightEnabled) liveState.appliedResistanceLb else liveState.targetWeightLb
                val dialFraction = ((displayLb - 5.0) / 195.0).toFloat().coerceIn(0.02f, 1f)
                val dialColor = if (liveState.weightEnabled) SwonalMobileColors.Magenta else SwonalMobileColors.Cyan

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(176.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.size(168.dp)) {
                        val strokePx = 12.dp.toPx()
                        val inset = strokePx / 2f
                        val arcSize = Size(size.width - strokePx, size.height - strokePx)
                        drawArc(
                            color = Color(0xFF1E293B),
                            startAngle = 135f,
                            sweepAngle = 270f,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                        )
                        drawArc(
                            color = dialColor,
                            startAngle = 135f,
                            sweepAngle = 270f * dialFraction,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "${displayLb.toInt()}",
                            color = SwonalMobileColors.TextPrimary,
                            style = TextStyle(
                                fontSize = 44.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum"
                            )
                        )
                        Text(
                            text = if (liveState.weightEnabled) "LIVE LB" else "TARGET LB",
                            color = dialColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 1.2.sp
                        )
                    }
                }

                // Weight Stepper Row (strictly disabled while weight is engaged)
                val controlsEnabled = !liveState.weightEnabled && liveState.connectionStatus == KioskConnectionStatus.CONNECTED
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (controlsEnabled) 1f else 0.4f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(-5.0 to "-5", -1.0 to "-1", 1.0 to "+1", 5.0 to "+5").forEach { (delta, label) ->
                        OutlinedButton(
                            onClick = { onAdjustWeight(liveState.targetWeightLb + delta) },
                            enabled = controlsEnabled,
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Border),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = SwonalMobileColors.FieldBg,
                                contentColor = SwonalMobileColors.TextPrimary
                            ),
                            contentPadding = PaddingValues(vertical = 10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                        }
                    }
                }
                if (liveState.weightEnabled) {
                    Text(
                        text = "Weight adjustments locked while resistance is engaged.",
                        color = SwonalMobileColors.Amber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Weight Mode & Modifier Card
            SwonalGlassCard {
                val controlsEnabled = !liveState.weightEnabled && liveState.connectionStatus == KioskConnectionStatus.CONNECTED
                Text(
                    text = "RESISTANCE MODE",
                    color = SwonalMobileColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .alpha(if (controlsEnabled) 1f else 0.45f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    WEIGHT_MODES.forEach { (key, label) ->
                        val selected = liveState.profileMode.equals(key, ignoreCase = true)
                        val shape = RoundedCornerShape(12.dp)
                        Box(
                            modifier = Modifier
                                .clip(shape)
                                .background(
                                    if (selected) SwonalMobileColors.Cyan else SwonalMobileColors.FieldBg
                                )
                                .border(
                                    1.dp,
                                    if (selected) SwonalMobileColors.Cyan else SwonalMobileColors.Border,
                                    shape
                                )
                                .clickable(enabled = controlsEnabled) { onSelectMode(key) }
                                .padding(horizontal = 14.dp, vertical = 9.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (selected) Color(0xFF020617) else SwonalMobileColors.TextPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                if (!liveState.profileMode.equals("standard", ignoreCase = true)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (controlsEnabled) 1f else 0.45f),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Mode Modifier",
                            color = SwonalMobileColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onAdjustModifier((liveState.modifierPct - 5).coerceAtLeast(0)) },
                                enabled = controlsEnabled,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text("-5%", fontWeight = FontWeight.Bold) }
                            Text(
                                text = "${liveState.modifierPct}%",
                                color = SwonalMobileColors.Cyan,
                                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, fontFeatureSettings = "tnum")
                            )
                            OutlinedButton(
                                onClick = { onAdjustModifier((liveState.modifierPct + 5).coerceAtMost(100)) },
                                enabled = controlsEnabled,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text("+5%", fontWeight = FontWeight.Bold) }
                        }
                    }
                }

                // Accessory Row
                Text(
                    text = "ACCESSORY",
                    color = SwonalMobileColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (controlsEnabled) 1f else 0.45f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ACCESSORIES.forEach { acc ->
                        val selected = liveState.accessory.equals(acc, ignoreCase = true)
                        val shape = RoundedCornerShape(10.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(if (selected) SwonalMobileColors.Amber.copy(alpha = 0.2f) else SwonalMobileColors.FieldBg)
                                .border(1.dp, if (selected) SwonalMobileColors.Amber else SwonalMobileColors.Border, shape)
                                .clickable(enabled = controlsEnabled) { onSelectAccessory(acc) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = acc,
                                color = if (selected) SwonalMobileColors.Amber else SwonalMobileColors.TextMuted,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                }
            }

            // Set Logging & Rest Timer Card
            SwonalGlassCard {
                if (restRemainingSec != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(SwonalMobileColors.Amber.copy(alpha = 0.16f))
                            .border(1.dp, SwonalMobileColors.Amber.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val m = restRemainingSec / 60L
                        val s = restRemainingSec % 60L
                        Text(
                            text = String.format(Locale.US, "REST TIMER  %d:%02d", m, s),
                            color = SwonalMobileColors.Amber,
                            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, fontFeatureSettings = "tnum")
                        )
                        OutlinedButton(
                            onClick = onSkipRest,
                            shape = RoundedCornerShape(10.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Amber),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.Amber),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) { Text("Skip", fontWeight = FontWeight.Bold) }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(45 to "Rest 45s", 60 to "Rest 60s", 90 to "Rest 90s").forEach { (secs, label) ->
                            OutlinedButton(
                                onClick = { onStartRest(secs) },
                                shape = RoundedCornerShape(10.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Border),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.TextMuted),
                                contentPadding = PaddingValues(vertical = 8.dp),
                                modifier = Modifier.weight(1f)
                            ) { Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onResetReps,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Border),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.TextPrimary),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        modifier = Modifier.weight(0.9f)
                    ) {
                        Text("Reset Reps", fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = onLogSet,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SwonalMobileColors.Magenta,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        modifier = Modifier.weight(1.4f)
                    ) {
                        Text("Complete & Log Set", fontWeight = FontWeight.ExtraBold)
                    }
                }

                if (liveState.activeSessionId != null) {
                    OutlinedButton(
                        onClick = onFinishWorkout,
                        enabled = !liveState.weightEnabled,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Emerald.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.Emerald),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Finish Active Workout", fontWeight = FontWeight.Bold)
                    }
                }

                actionFeedback?.let { msg ->
                    Text(
                        text = msg,
                        color = SwonalMobileColors.Cyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}
