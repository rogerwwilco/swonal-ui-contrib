package com.swonal.wear.ui

import android.os.Bundle
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import com.swonal.wear.health.WearPermissions
import com.swonal.wear.health.WearWorkoutPhase
import com.swonal.wear.net.NsdKioskDiscovery
import com.swonal.wear.service.SwonalWorkoutService

class WearMainActivity : ComponentActivity() {

    private lateinit var nsdDiscovery: NsdKioskDiscovery
    private var pendingStartWorkoutAction: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val pending = pendingStartWorkoutAction
        pendingStartWorkoutAction = null
        if (pending != null && WearPermissions.hasHealthFgsPermissions(this)) {
            pending()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nsdDiscovery = NsdKioskDiscovery(this)
        SwonalWorkoutService.ensureRunning(this)
        requestMissingPermissions()

        setContent {
            SwonalWearTheme {
                val uiState by SwonalWorkoutService.uiState.collectAsState()
                val discoveredKiosks by nsdDiscovery.kiosks.collectAsState()
                val isScanning by nsdDiscovery.isScanning.collectAsState()
                val navController = rememberSwipeDismissableNavController()
                val view = LocalView.current

                // Remember initial start destination so recompositions don't reset navigation.
                val startDestination = remember {
                    if (uiState.exercise.phase == WearWorkoutPhase.ACTIVE ||
                        uiState.exercise.phase == WearWorkoutPhase.PAUSED
                    ) {
                        ROUTE_WORKOUT
                    } else {
                        ROUTE_HOME
                    }
                }

                // Auto-navigate to workout HUD if an active workout begins (e.g., auto-started by Kiosk)
                LaunchedEffect(uiState.exercise.phase) {
                    if (uiState.exercise.phase == WearWorkoutPhase.ACTIVE &&
                        navController.currentDestination?.route != ROUTE_WORKOUT
                    ) {
                        navController.navigate(ROUTE_WORKOUT) {
                            launchSingleTop = true
                        }
                    }
                }

                // Hardware Safety Invariant: if weight engages while in Settings/Summary, unwind to main HUD/Home
                LaunchedEffect(uiState.kiosk.weightEnabled) {
                    val route = navController.currentDestination?.route
                    if (uiState.kiosk.weightEnabled && (route == ROUTE_SETTINGS || route == ROUTE_SUMMARY)) {
                        val target = if (uiState.exercise.phase == WearWorkoutPhase.ACTIVE ||
                            uiState.exercise.phase == WearWorkoutPhase.PAUSED
                        ) {
                            ROUTE_WORKOUT
                        } else {
                            ROUTE_HOME
                        }
                        navController.navigate(target) {
                            popUpTo(ROUTE_HOME) { inclusive = false }
                            launchSingleTop = true
                        }
                    }
                }

                val triggerStartWorkout: () -> Unit = {
                    val launchWorkout = {
                        SwonalWorkoutService.sendAction(
                            this@WearMainActivity,
                            SwonalWorkoutService.ACTION_START_WORKOUT
                        )
                        navController.navigate(ROUTE_WORKOUT) { launchSingleTop = true }
                    }
                    if (WearPermissions.hasHealthFgsPermissions(this@WearMainActivity)) {
                        launchWorkout()
                    } else {
                        pendingStartWorkoutAction = launchWorkout
                        requestMissingPermissions()
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    SwipeDismissableNavHost(
                        navController = navController,
                        startDestination = startDestination
                    ) {
                        composable(ROUTE_HOME) {
                            HomeScreen(
                                uiState = uiState,
                                discoveredKiosks = discoveredKiosks,
                                onConnectDiscovered = { kiosk ->
                                    SwonalWorkoutService.updateConfig(
                                        this@WearMainActivity,
                                        uiState.config.copy(baseUrl = kiosk.baseUrl)
                                    )
                                },
                                onStartWorkout = triggerStartWorkout,
                                onOpenSummary = {
                                    navController.navigate(ROUTE_SUMMARY) { launchSingleTop = true }
                                },
                                onOpenSettings = {
                                    navController.navigate(ROUTE_SETTINGS) { launchSingleTop = true }
                                }
                            )
                        }

                        composable(ROUTE_WORKOUT) {
                            WorkoutHudScreen(
                                uiState = uiState,
                                onPause = {
                                    SwonalWorkoutService.sendAction(
                                        this@WearMainActivity,
                                        SwonalWorkoutService.ACTION_PAUSE_WORKOUT
                                    )
                                },
                                onResume = {
                                    SwonalWorkoutService.sendAction(
                                        this@WearMainActivity,
                                        SwonalWorkoutService.ACTION_RESUME_WORKOUT
                                    )
                                },
                                onEndWorkout = {
                                    SwonalWorkoutService.sendAction(
                                        this@WearMainActivity,
                                        SwonalWorkoutService.ACTION_END_WORKOUT
                                    )
                                    navController.navigate(ROUTE_SUMMARY) {
                                        popUpTo(ROUTE_HOME) { inclusive = false }
                                        launchSingleTop = true
                                    }
                                }
                            )
                        }

                        composable(ROUTE_SUMMARY) {
                            SummaryScreen(
                                workout = uiState.lastCompletedWorkout,
                                pendingSyncCount = uiState.pendingSyncCount,
                                onDone = {
                                    navController.popBackStack(ROUTE_HOME, inclusive = false)
                                }
                            )
                        }

                        composable(ROUTE_SETTINGS) {
                            SettingsScreen(
                                config = uiState.config,
                                discoveredKiosks = discoveredKiosks,
                                isScanning = isScanning,
                                onRescan = {
                                    nsdDiscovery.stopDiscovery()
                                    nsdDiscovery.startDiscovery()
                                },
                                onSaveConfig = { updated ->
                                    SwonalWorkoutService.updateConfig(this@WearMainActivity, updated)
                                }
                            )
                        }
                    }

                    // Hardware Safety Invariant: Pinned, round-bezel-safe emergency WEIGHT OFF across ALL screens
                    // whenever resistance is engaged (or an offline WEIGHT OFF error needs immediate attention).
                    if (uiState.kiosk.weightEnabled || uiState.weightOffError != null) {
                        EmergencyWeightOffOverlay(
                            weightEnabled = uiState.kiosk.weightEnabled,
                            appliedLb = uiState.kiosk.appliedResistanceLb.toInt(),
                            errorMessage = uiState.weightOffError,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                SwonalWorkoutService.sendEmergencyWeightOff(this@WearMainActivity)
                            },
                            modifier = Modifier.align(Alignment.BottomCenter)
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        nsdDiscovery.startDiscovery()
    }

    override fun onStop() {
        nsdDiscovery.stopDiscovery()
        super.onStop()
    }

    private fun requestMissingPermissions() {
        val missing = WearPermissions.missingPermissions(this)
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private companion object {
        const val ROUTE_HOME = "home"
        const val ROUTE_WORKOUT = "workout"
        const val ROUTE_SUMMARY = "summary"
        const val ROUTE_SETTINGS = "settings"
    }
}
