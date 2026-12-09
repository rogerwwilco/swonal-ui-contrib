package com.swonal.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Switch
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.ToggleChip
import com.swonal.wear.net.DiscoveredKiosk
import com.swonal.wear.shared.WearConnectionConfig

@Composable
fun SettingsScreen(
    config: WearConnectionConfig,
    discoveredKiosks: List<DiscoveredKiosk>,
    isScanning: Boolean,
    onRescan: () -> Unit,
    onSaveConfig: (WearConnectionConfig) -> Unit
) {
    val listState = rememberScalingLazyListState()

    Scaffold(
        timeText = { TimeText() },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(top = 28.dp, bottom = 36.dp, start = 10.dp, end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item {
                Text(
                    text = "Settings",
                    color = SwonalWearColors.CyanAccent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            item {
                Text(
                    text = config.baseUrl.ifBlank { "No Kiosk URL set (use LAN scan or Phone app)" },
                    color = SwonalWearColors.TextMuted,
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            item {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onRescan,
                    colors = ChipDefaults.secondaryChipColors(),
                    label = { Text(if (isScanning) "Scanning LAN…" else "Scan for Kiosk") }
                )
            }

            items(discoveredKiosks) { kiosk ->
                val isSelected = config.normalizedBaseUrl() == kiosk.baseUrl
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onSaveConfig(config.copy(baseUrl = kiosk.baseUrl)) },
                    colors = if (isSelected) {
                        ChipDefaults.primaryChipColors(
                            backgroundColor = SwonalWearColors.Emerald,
                            contentColor = SwonalWearColors.Background
                        )
                    } else {
                        ChipDefaults.secondaryChipColors()
                    },
                    label = { Text(kiosk.serviceName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text(kiosk.baseUrl, fontSize = 10.sp, maxLines = 1) }
                )
            }

            item {
                ToggleChip(
                    modifier = Modifier.fillMaxWidth(),
                    checked = config.autoStartWithKiosk,
                    onCheckedChange = { enabled ->
                        onSaveConfig(config.copy(autoStartWithKiosk = enabled))
                    },
                    label = { Text("Auto-start", fontSize = 12.sp) },
                    secondaryLabel = { Text("Follow Kiosk workout", fontSize = 10.sp) },
                    toggleControl = {
                        Switch(checked = config.autoStartWithKiosk)
                    }
                )
            }

            item {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val next = if (config.maxHrBpm >= 210) 150 else config.maxHrBpm + 5
                        onSaveConfig(config.copy(maxHrBpm = next))
                    },
                    colors = ChipDefaults.secondaryChipColors(),
                    label = { Text("Max HR: ${config.maxHrBpm} BPM") },
                    secondaryLabel = { Text("Tap to cycle (+5 BPM)", fontSize = 10.sp) }
                )
            }
        }
    }
}
