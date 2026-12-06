package com.swonal.wear.companion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swonal.wear.shared.SwonalLiveState

@Composable
fun WorkoutsScreen(
    liveState: SwonalLiveState,
    feedback: String?,
    onStartRoutine: (templateId: String, name: String) -> Unit
) {
    var subTab by remember { mutableIntStateOf(0) } // 0 = Routines, 1 = Exercises
    var searchQuery by remember { mutableStateOf("") }
    var selectedMuscle by remember { mutableStateOf("All") }

    val muscleGroups = remember(liveState.exercises) {
        listOf("All") + liveState.exercises.mapNotNull { it.muscleGroup.takeIf { m -> m.isNotBlank() } }
            .distinct().sorted()
    }

    val filteredExercises = remember(liveState.exercises, searchQuery, selectedMuscle) {
        val q = searchQuery.trim().lowercase()
        liveState.exercises.filter { ex ->
            (selectedMuscle == "All" || ex.muscleGroup.equals(selectedMuscle, ignoreCase = true)) &&
                (q.isEmpty() || ex.name.lowercase().contains(q) || ex.muscleGroup.lowercase().contains(q))
        }
    }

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
                    text = "Workouts & Library",
                    color = SwonalMobileColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                StatusPill(
                    text = "${liveState.templates.size} ROUTINES",
                    color = SwonalMobileColors.Cyan
                )
            }

            // Segmented Toggle: Routines | Exercises
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SwonalMobileColors.FieldBg)
                    .border(1.dp, SwonalMobileColors.Border, RoundedCornerShape(14.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("Routines (${liveState.templates.size})", "Exercises (${liveState.exercises.size})").forEachIndexed { idx, label ->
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

            feedback?.let { msg ->
                Text(text = msg, color = SwonalMobileColors.Cyan, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }

            if (subTab == 0) {
                if (liveState.templates.isEmpty()) {
                    SwonalGlassCard {
                        Text(
                            text = "No routines loaded yet",
                            color = SwonalMobileColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Connect to your Swonal Kiosk or Server in Watch & Health to browse and launch your saved routines.",
                            color = SwonalMobileColors.TextMuted,
                            fontSize = 12.5.sp
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(liveState.templates, key = { it.id }) { tpl ->
                            SwonalGlassCard {
                                Text(
                                    text = tpl.name,
                                    color = SwonalMobileColors.TextPrimary,
                                    fontSize = 15.5.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!tpl.description.isNullOrBlank()) {
                                    Text(
                                        text = tpl.description!!,
                                        color = SwonalMobileColors.TextMuted,
                                        fontSize = 12.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Button(
                                    onClick = { onStartRoutine(tpl.id, tpl.name) },
                                    enabled = !liveState.weightEnabled,
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = SwonalMobileColors.Magenta,
                                        contentColor = Color.White
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = if (liveState.weightEnabled) "Turn Weight OFF to Start" else "Start Routine on Kiosk",
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("Search exercises…") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = SwonalMobileColors.Cyan,
                        unfocusedBorderColor = SwonalMobileColors.Border,
                        focusedContainerColor = SwonalMobileColors.FieldBg,
                        unfocusedContainerColor = SwonalMobileColors.FieldBg,
                        focusedTextColor = SwonalMobileColors.TextPrimary,
                        unfocusedTextColor = SwonalMobileColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    muscleGroups.forEach { mg ->
                        val active = selectedMuscle == mg
                        val shape = RoundedCornerShape(999.dp)
                        Box(
                            modifier = Modifier
                                .clip(shape)
                                .background(if (active) SwonalMobileColors.Cyan.copy(alpha = 0.2f) else SwonalMobileColors.FieldBg)
                                .border(1.dp, if (active) SwonalMobileColors.Cyan else SwonalMobileColors.Border, shape)
                                .clickable { selectedMuscle = mg }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = mg,
                                color = if (active) SwonalMobileColors.Cyan else SwonalMobileColors.TextMuted,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(filteredExercises, key = { it.id }) { ex ->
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
                                    text = ex.name,
                                    color = SwonalMobileColors.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = ex.muscleGroup.ifBlank { "General" },
                                    color = SwonalMobileColors.TextMuted,
                                    fontSize = 11.5.sp
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            StatusPill(text = ex.accessory, color = SwonalMobileColors.Amber)
                        }
                    }
                }
            }
        }
    }
}
