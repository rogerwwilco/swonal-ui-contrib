package com.swonal.wear.companion.ui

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swonal.wear.companion.BuildConfig
import com.swonal.wear.companion.health.HealthConnectAvailability
import com.swonal.wear.companion.net.MobileDiscoveredKiosk
import com.swonal.wear.companion.sync.SyncedWorkoutLogEntry
import com.swonal.wear.companion.update.MobileUpdateInfo
import java.io.File

@Composable
fun WatchHealthScreen(
    baseUrl: String,
    onBaseUrlChange: (String) -> Unit,
    apiToken: String,
    onApiTokenChange: (String) -> Unit,
    maxHrText: String,
    onMaxHrChange: (String) -> Unit,
    autoStart: Boolean,
    onAutoStartChange: (Boolean) -> Unit,
    discoveredKiosks: List<MobileDiscoveredKiosk>,
    onRescanLan: () -> Unit,
    onSelectDiscoveredKiosk: (MobileDiscoveredKiosk) -> Unit,
    statusMessage: String?,
    statusIsError: Boolean,
    syncHistory: List<SyncedWorkoutLogEntry>,
    hcAvailability: HealthConnectAvailability,
    hcGranted: Boolean,
    onRequestHealthPermissions: () -> Unit,
    onConnectAndTest: () -> Unit,
    onPushToWatch: () -> Unit,
    availableUpdate: MobileUpdateInfo?,
    isCheckingUpdate: Boolean,
    isInstallingUpdate: Boolean,
    updateProgressPct: Int,
    updateStatusMessage: String?,
    updateStatusIsError: Boolean,
    onCheckForUpdate: () -> Unit,
    onInstallUpdate: (MobileUpdateInfo) -> Unit,
    isDownloadingWearApk: Boolean,
    isPushingWearApk: Boolean,
    wearProgressPct: Int,
    downloadedWearApk: File?,
    downloadedWearVersion: String?,
    wearStatusMessage: String?,
    wearStatusIsError: Boolean,
    onDownloadWearApk: () -> Unit,
    onPushWearApkToWatch: (File) -> Unit,
    onShareWearApk: (File) -> Unit
) {
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = SwonalMobileColors.Cyan,
        unfocusedBorderColor = SwonalMobileColors.Border,
        focusedLabelColor = SwonalMobileColors.Cyan,
        unfocusedLabelColor = SwonalMobileColors.TextMuted,
        focusedContainerColor = SwonalMobileColors.FieldBg,
        unfocusedContainerColor = SwonalMobileColors.FieldBg,
        focusedTextColor = SwonalMobileColors.TextPrimary,
        unfocusedTextColor = SwonalMobileColors.TextPrimary,
        cursorColor = SwonalMobileColors.Cyan
    )

    SwonalAtmosphericBox {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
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
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Watch & Google Health Bridge",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                val (pillText, pillColor) = when {
                    hcAvailability != HealthConnectAvailability.AVAILABLE -> "HC OFFLINE" to SwonalMobileColors.Amber
                    hcGranted -> "SYNC READY" to SwonalMobileColors.Emerald
                    else -> "SETUP" to SwonalMobileColors.Cyan
                }
                StatusPill(text = pillText, color = pillColor)
            }

            // 1. Google Health Connect Card
            SwonalGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "GOOGLE HEALTH CONNECT",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp
                    )
                    val dotColor = when {
                        hcAvailability == HealthConnectAvailability.AVAILABLE && hcGranted -> SwonalMobileColors.Emerald
                        hcAvailability == HealthConnectAvailability.AVAILABLE -> SwonalMobileColors.Cyan
                        else -> SwonalMobileColors.Amber
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                }
                val hcText = when {
                    hcAvailability == HealthConnectAvailability.UNAVAILABLE ->
                        "Health Connect is unavailable on this Android device."
                    hcAvailability == HealthConnectAvailability.UPDATE_REQUIRED ->
                        "Update Google Health Connect from the Play Store to enable workout sync."
                    hcGranted ->
                        "Connected — Pixel Watch strength workouts, heart rate series, and calories sync automatically."
                    else ->
                        "Grant write-only Health Connect permissions to save Pixel Watch Swonal workouts."
                }
                Text(
                    text = hcText,
                    color = SwonalMobileColors.TextPrimary,
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp
                )
                if (hcAvailability == HealthConnectAvailability.AVAILABLE && !hcGranted) {
                    Button(
                        onClick = onRequestHealthPermissions,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SwonalMobileColors.Cyan,
                            contentColor = Color(0xFF020617)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Grant Health Connect Permissions", fontWeight = FontWeight.Bold)
                    }
                }
            }

            // 2. Kiosk Connection, LAN Discovery & Pixel Watch Config Push Card
            SwonalGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SWONAL KIOSK & PIXEL WATCH",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(SwonalMobileColors.Cyan.copy(alpha = 0.14f))
                            .border(0.75.dp, SwonalMobileColors.Cyan.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                            .clickable(onClick = onRescanLan)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "FIND TONAL",
                            color = SwonalMobileColors.Cyan,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.8.sp
                        )
                    }
                }

                if (discoveredKiosks.isNotEmpty()) {
                    Text(
                        text = "Nearby Kiosks on Wi-Fi (tap to connect):",
                        color = SwonalMobileColors.Cyan,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    discoveredKiosks.forEach { kiosk ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(SwonalMobileColors.Cyan.copy(alpha = 0.12f))
                                .border(1.dp, SwonalMobileColors.Cyan.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                .clickable { onSelectDiscoveredKiosk(kiosk) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = kiosk.serviceName,
                                    color = SwonalMobileColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = kiosk.baseUrl,
                                    color = SwonalMobileColors.Cyan,
                                    fontSize = 11.sp
                                )
                            }
                            Text(
                                text = "USE",
                                color = SwonalMobileColors.Cyan,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = onBaseUrlChange,
                    label = { Text("Kiosk (:53013) or Server (:3000) URL") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiToken,
                    onValueChange = onApiTokenChange,
                    label = { Text("API Token (optional, if passcode lock is on)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = maxHrText,
                    onValueChange = { onMaxHrChange(it.filter { ch -> ch.isDigit() }.take(3)) },
                    label = { Text("Max Heart Rate (BPM)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(SwonalMobileColors.FieldBg)
                        .border(0.75.dp, SwonalMobileColors.Border, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto-start watch workout",
                            color = SwonalMobileColors.TextPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Syncs with active Kiosk sessions",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = autoStart,
                        onCheckedChange = onAutoStartChange,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF020617),
                            checkedTrackColor = SwonalMobileColors.Cyan,
                            uncheckedThumbColor = SwonalMobileColors.TextMuted,
                            uncheckedTrackColor = SwonalMobileColors.CardTop
                        )
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onConnectAndTest,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Cyan.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.Cyan),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Connect", fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = onPushToWatch,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SwonalMobileColors.Magenta,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        modifier = Modifier.weight(1.3f)
                    ) {
                        Text("Push to Pixel Watch", fontWeight = FontWeight.ExtraBold)
                    }
                }

                statusMessage?.let { msg ->
                    val msgColor = if (statusIsError) SwonalMobileColors.Amber else SwonalMobileColors.Emerald
                    Text(
                        text = msg,
                        color = msgColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // 3. App & Pixel Watch Updates Card (Auto-Update + Delta Diffs + Matching Wear APK)
            SwonalGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "APP & WATCH UPDATES",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp
                    )
                    StatusPill(text = "v${BuildConfig.VERSION_NAME}", color = SwonalMobileColors.Cyan)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onCheckForUpdate,
                        enabled = !isCheckingUpdate && !isInstallingUpdate,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Cyan.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.Cyan),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (isCheckingUpdate) "Checking…" else "Check Updates",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (availableUpdate != null) {
                        Button(
                            onClick = { onInstallUpdate(availableUpdate) },
                            enabled = !isInstallingUpdate,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SwonalMobileColors.Emerald,
                                contentColor = Color(0xFF020617)
                            ),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            modifier = Modifier.weight(1.2f)
                        ) {
                            Text(
                                text = if (isInstallingUpdate) "Updating…" else "Update v${availableUpdate.versionName}",
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                }

                if (isInstallingUpdate) {
                    LinearProgressIndicator(
                        progress = { (updateProgressPct / 100f).coerceIn(0f, 1f) },
                        color = SwonalMobileColors.Cyan,
                        trackColor = SwonalMobileColors.FieldBg,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                updateStatusMessage?.let { msg ->
                    Text(
                        text = msg,
                        color = if (updateStatusIsError) SwonalMobileColors.Amber else SwonalMobileColors.Emerald,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                HorizontalDivider(color = SwonalMobileColors.Border)

                Text(
                    text = "PIXEL WATCH APP (v${BuildConfig.VERSION_NAME})",
                    color = SwonalMobileColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.1.sp
                )
                Text(
                    text = "Download the matching Wear OS APK (v${BuildConfig.VERSION_NAME}) to push directly over Bluetooth Wear Link or share to a Wear sideloader (Wear Installer 2 / Bugjaeger).",
                    color = SwonalMobileColors.TextMuted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )

                Button(
                    onClick = onDownloadWearApk,
                    enabled = !isDownloadingWearApk && !isPushingWearApk,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SwonalMobileColors.Cyan,
                        contentColor = Color(0xFF020617)
                    ),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val label = when {
                        isDownloadingWearApk -> "Downloading Wear APK…"
                        downloadedWearVersion != null -> "Re-download Wear APK (v${BuildConfig.VERSION_NAME})"
                        else -> "Download Wear APK (v${BuildConfig.VERSION_NAME})"
                    }
                    Text(label, fontWeight = FontWeight.ExtraBold)
                }

                if (downloadedWearApk != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { onPushWearApkToWatch(downloadedWearApk) },
                            enabled = !isPushingWearApk && !isDownloadingWearApk,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SwonalMobileColors.Magenta,
                                contentColor = Color.White
                            ),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            modifier = Modifier.weight(1.1f)
                        ) {
                            Text(
                                text = if (isPushingWearApk) "Pushing…" else "Push to Watch",
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                        OutlinedButton(
                            onClick = { onShareWearApk(downloadedWearApk) },
                            enabled = !isDownloadingWearApk,
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Cyan.copy(alpha = 0.6f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.Cyan),
                            contentPadding = PaddingValues(vertical = 12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Share / Sideload", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                if (isDownloadingWearApk || isPushingWearApk) {
                    LinearProgressIndicator(
                        progress = { (wearProgressPct / 100f).coerceIn(0f, 1f) },
                        color = if (isPushingWearApk) SwonalMobileColors.Magenta else SwonalMobileColors.Cyan,
                        trackColor = SwonalMobileColors.FieldBg,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                wearStatusMessage?.let { msg ->
                    Text(
                        text = msg,
                        color = if (wearStatusIsError) SwonalMobileColors.Amber else SwonalMobileColors.Emerald,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // 4. Recent Google Health Connect Sync Log
            SwonalGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "RECENT SYNCED WORKOUTS",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp
                    )
                    StatusPill(text = "${syncHistory.size} SYNCED", color = SwonalMobileColors.Cyan)
                }
                if (syncHistory.isEmpty()) {
                    Text(
                        text = "Completed Pixel Watch workouts will appear here automatically once written to Google Health Connect.",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp
                    )
                } else {
                    syncHistory.take(10).forEach { entry: SyncedWorkoutLogEntry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(SwonalMobileColors.FieldBg)
                                .border(0.75.dp, SwonalMobileColors.Border, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.title,
                                    color = SwonalMobileColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${entry.totalCaloriesKcal.toInt()} kcal" +
                                        (entry.averageBpm?.let { " · ♥ Avg $it BPM" } ?: ""),
                                    color = SwonalMobileColors.Emerald,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            Text(
                                text = "${entry.recordCount} HC",
                                color = SwonalMobileColors.Cyan,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}
