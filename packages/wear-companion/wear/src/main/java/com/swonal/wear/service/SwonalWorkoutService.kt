package com.swonal.wear.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.swonal.wear.health.WearExerciseMetrics
import com.swonal.wear.health.WearHealthServicesManager
import com.swonal.wear.health.WearPermissions
import com.swonal.wear.health.WearWorkoutPhase
import com.swonal.wear.net.WearSecureStore
import com.swonal.wear.shared.CompletedWorkoutPayload
import com.swonal.wear.shared.HeartRateSessionAccumulator
import com.swonal.wear.shared.HeartRateZones
import com.swonal.wear.shared.KioskConnectionStatus
import com.swonal.wear.shared.SwonalLiveState
import com.swonal.wear.shared.SwonalNetworkClient
import com.swonal.wear.shared.WearConnectionConfig
import com.swonal.wear.sync.WearWorkoutSyncClient
import com.swonal.wear.ui.WearMainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class SwonalWearUiSnapshot(
    val config: WearConnectionConfig = WearConnectionConfig(),
    val kiosk: SwonalLiveState = SwonalLiveState(),
    val exercise: WearExerciseMetrics = WearExerciseMetrics(),
    val lastCompletedWorkout: CompletedWorkoutPayload? = null,
    val pendingSyncCount: Int = 0,
    val weightOffError: String? = null
)

/**
 * Foreground Health Service running on the Pixel Watch during active workouts and live Kiosk sessions.
 *
 * Responsibilities:
 * 1. Drives Google Health Services (`ExerciseClient`) for PPG HR + Calories with an Ongoing Activity.
 * 2. Streams live BPM samples (throttled to <= 1 Hz) to Swonal Kiosk/Server `POST /api/heart-rate`.
 * 3. Subscribes to Swonal `/ws` telemetry and auto-starts/stops workouts when configured.
 * 4. Exposes emergency `WEIGHT OFF` (`disable_weight`) unconditionally with error feedback if offline.
 * 5. Persists completed workouts and pushes them via DataClient Asset to the phone companion for Health Connect.
 */
class SwonalWorkoutService : LifecycleService() {

    private lateinit var store: WearSecureStore
    private lateinit var syncClient: WearWorkoutSyncClient
    private lateinit var networkClient: SwonalNetworkClient
    private lateinit var healthServices: WearHealthServicesManager

    private var hrAccumulator = HeartRateSessionAccumulator()
    private var lastHrPushMs = 0L
    private var lastOngoingUpdateMs = 0L
    private var lastOngoingPhase: WearWorkoutPhase? = null
    private var trackedKioskSessionId: String? = null
    private var accumulatedReps = 0
    private var lastRepCount = 0
    private var accumulatedVolumeLb = 0.0
    private var activeWorkoutTitle = "Swonal Strength Training"
    private val endingWorkout = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        store = WearSecureStore(this)
        syncClient = WearWorkoutSyncClient(this)
        networkClient = SwonalNetworkClient(scope = lifecycleScope)
        healthServices = WearHealthServicesManager(
            context = this,
            onHeartRateSample = { bpm, epochMs -> handleHeartRateSample(bpm, epochMs) },
            onExternalExerciseEnded = { endWorkoutInternal() }
        )

        ensureNotificationChannel()

        // Load encrypted config and pending queue off the main thread.
        lifecycleScope.launch(Dispatchers.IO) {
            val initialConfig = store.loadConfig()
            val pendingCount = store.loadPendingWorkouts().size
            withContext(Dispatchers.Main) {
                hrAccumulator = HeartRateSessionAccumulator(HeartRateZones.fromMaxHr(initialConfig.maxHrBpm))
                _uiState.update {
                    it.copy(
                        config = initialConfig,
                        exercise = WearExerciseMetrics(phase = WearWorkoutPhase.IDLE),
                        pendingSyncCount = pendingCount,
                        weightOffError = null
                    )
                }
                if (initialConfig.isConfigured()) {
                    networkClient.connect(initialConfig)
                }
            }
            flushPendingWorkouts()
        }

        // Observe Kiosk live state
        lifecycleScope.launch {
            networkClient.liveState.collect { live ->
                val prevKiosk = _uiState.value.kiosk
                _uiState.update { current ->
                    current.copy(
                        kiosk = live,
                        // Clear any prior WEIGHT OFF delivery error once weight is off or socket reconnects
                        weightOffError = if (!live.weightEnabled || live.connectionStatus == KioskConnectionStatus.CONNECTED) {
                            null
                        } else {
                            current.weightOffError
                        }
                    )
                }
                handleKioskTelemetryUpdate(prevKiosk, live)
            }
        }

        // Observe Wear OS Health Services metrics
        lifecycleScope.launch {
            healthServices.metrics.collect { metrics ->
                _uiState.update { it.copy(exercise = metrics) }
                if (metrics.phase == WearWorkoutPhase.ACTIVE || metrics.phase == WearWorkoutPhase.PAUSED) {
                    updateOngoingNotificationThrottled(metrics)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START_WORKOUT -> startWorkoutInternal(fromForegroundStart = true)
            ACTION_PAUSE_WORKOUT -> lifecycleScope.launch {
                hrAccumulator.pause()
                healthServices.pauseWorkout()
            }
            ACTION_RESUME_WORKOUT -> lifecycleScope.launch {
                healthServices.resumeWorkout()
            }
            ACTION_END_WORKOUT -> endWorkoutInternal()
            ACTION_DISABLE_WEIGHT -> sendDisableWeightInternal()
            ACTION_RECONNECT -> lifecycleScope.launch(Dispatchers.IO) {
                val cfg = store.loadConfig()
                withContext(Dispatchers.Main) { applyConfigInternal(cfg, persist = false) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        healthServices.clearCallbackNonBlocking()
        networkClient.close()
        _uiState.update {
            it.copy(
                exercise = WearExerciseMetrics(phase = WearWorkoutPhase.IDLE),
                weightOffError = null
            )
        }
        super.onDestroy()
    }

    private fun handleHeartRateSample(bpm: Int, epochMs: Long) {
        hrAccumulator.record(bpm, epochMs)
        val cfg = _uiState.value.config
        if (!cfg.isConfigured()) return
        if (epochMs - lastHrPushMs < HR_PUSH_INTERVAL_MS) return
        lastHrPushMs = epochMs

        lifecycleScope.launch(Dispatchers.IO) {
            networkClient.pushHeartRate(
                baseUrl = cfg.baseUrl,
                apiToken = cfg.apiToken,
                bpm = bpm,
                sensorName = cfg.sensorName
            ).onFailure { err ->
                Log.d(TAG, "HR push skipped/failed: ${err.message}")
            }
        }
    }

    private fun handleKioskTelemetryUpdate(prev: SwonalLiveState, live: SwonalLiveState) {
        val phase = _uiState.value.exercise.phase

        // Track cumulative reps & approximate volume while a workout is active.
        // Ignore replayed snapshot frames on reconnect so reps aren't double-counted.
        if (phase == WearWorkoutPhase.ACTIVE) {
            if (!live.lastTelemetryWasSnapshot && live.repCount > lastRepCount) {
                val delta = live.repCount - lastRepCount
                accumulatedReps += delta
                val weight = live.appliedResistanceLb.takeIf { it > 0.0 } ?: live.targetWeightLb
                accumulatedVolumeLb += delta * weight
            }
            if (live.connectionStatus == KioskConnectionStatus.CONNECTED) {
                lastRepCount = live.repCount
            }
            if (!live.activeExerciseName.isNullOrBlank()) {
                activeWorkoutTitle = "Swonal — ${live.activeExerciseName}"
            }
        }

        val cfg = _uiState.value.config
        if (!cfg.autoStartWithKiosk) return

        // Auto-start Wear OS workout when Kiosk starts a session (gracefully skips if FGS start is blocked in background)
        if (phase == WearWorkoutPhase.IDLE &&
            prev.activeSessionId == null &&
            !live.activeSessionId.isNullOrBlank()
        ) {
            trackedKioskSessionId = live.activeSessionId
            startWorkoutInternal(fromForegroundStart = false)
        }

        // Auto-end Wear OS workout when the tracked Kiosk session ends
        if ((phase == WearWorkoutPhase.ACTIVE || phase == WearWorkoutPhase.PAUSED) &&
            trackedKioskSessionId != null &&
            prev.activeSessionId == trackedKioskSessionId &&
            live.activeSessionId == null
        ) {
            endWorkoutInternal()
        }
    }

    private fun startWorkoutInternal(fromForegroundStart: Boolean) {
        val currentPhase = _uiState.value.exercise.phase
        if (currentPhase == WearWorkoutPhase.ACTIVE || currentPhase == WearWorkoutPhase.PREPARING) {
            if (fromForegroundStart) {
                // Satisfy startForegroundService() contract if re-invoked while already active.
                startForegroundWithOngoingActivity(_uiState.value.exercise)
            }
            return
        }

        if (!WearPermissions.hasHealthFgsPermissions(this)) {
            Log.w(TAG, "Cannot start Health FGS: missing required sensor/activity permissions")
            _uiState.update {
                it.copy(
                    exercise = it.exercise.copy(
                        phase = WearWorkoutPhase.IDLE,
                        errorMessage = "Grant Heart Rate & Activity permissions on watch"
                    )
                )
            }
            if (fromForegroundStart) {
                stopSelf()
            }
            return
        }

        val startedForeground = startForegroundWithOngoingActivity(_uiState.value.exercise)
        if (!startedForeground) {
            _uiState.update {
                it.copy(
                    exercise = it.exercise.copy(
                        phase = WearWorkoutPhase.IDLE,
                        errorMessage = "Open Swonal Watch app to start workout"
                    )
                )
            }
            return
        }

        val cfg = _uiState.value.config
        hrAccumulator = HeartRateSessionAccumulator(HeartRateZones.fromMaxHr(cfg.maxHrBpm))
        accumulatedReps = 0
        lastRepCount = _uiState.value.kiosk.repCount
        accumulatedVolumeLb = 0.0
        activeWorkoutTitle = _uiState.value.kiosk.activeExerciseName
            ?.takeIf { it.isNotBlank() }
            ?.let { "Swonal — $it" }
            ?: "Swonal Strength Training"
        trackedKioskSessionId = _uiState.value.kiosk.activeSessionId
        lastOngoingUpdateMs = 0L
        lastOngoingPhase = null

        lifecycleScope.launch {
            val result = healthServices.startWorkout()
            if (result.isFailure) {
                // Never leave a zombie foreground service if ExerciseClient failed to start.
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }

    private fun endWorkoutInternal() {
        val phase = _uiState.value.exercise.phase
        if (phase == WearWorkoutPhase.IDLE || phase == WearWorkoutPhase.ENDING) return
        if (!endingWorkout.compareAndSet(false, true)) return

        lifecycleScope.launch {
            try {
                val endedAt = System.currentTimeMillis()
                val finalMetrics = healthServices.endWorkout().getOrElse { _uiState.value.exercise }
                val hrSummary = hrAccumulator.summary()
                val hrSamples = hrAccumulator.samplesSnapshot()

                val startedAt = finalMetrics.startedAtEpochMs.takeIf { it > 0L }
                    ?: (endedAt - finalMetrics.activeDurationMs.coerceAtLeast(1_000L))

                val payload = CompletedWorkoutPayload(
                    workoutId = UUID.randomUUID().toString(),
                    kioskSessionId = trackedKioskSessionId,
                    title = activeWorkoutTitle,
                    startedAtEpochMs = startedAt,
                    endedAtEpochMs = endedAt.coerceAtLeast(startedAt + 1_000L),
                    totalCaloriesKcal = finalMetrics.totalCaloriesKcal,
                    averageBpm = hrSummary?.averageBpm,
                    peakBpm = hrSummary?.peakBpm,
                    totalReps = accumulatedReps,
                    totalVolumeLb = accumulatedVolumeLb,
                    zoneMs = hrSummary?.zoneMs ?: listOf(0L, 0L, 0L, 0L, 0L),
                    hrSamples = hrSamples,
                    notes = buildString {
                        append("Recorded with Swonal Watch")
                        if (accumulatedReps > 0) append(" • $accumulatedReps reps")
                        if (accumulatedVolumeLb > 0.0) append(" • ${accumulatedVolumeLb.toInt()} lb volume")
                        if (hrSummary != null) append(" • Avg ${hrSummary.averageBpm} BPM (Peak ${hrSummary.peakBpm})")
                    }
                )

                trackedKioskSessionId = null
                val pendingCount = withContext(Dispatchers.IO) {
                    store.enqueuePendingWorkout(payload)
                    store.loadPendingWorkouts().size
                }
                _uiState.update {
                    it.copy(
                        lastCompletedWorkout = payload,
                        pendingSyncCount = pendingCount
                    )
                }

                stopForeground(STOP_FOREGROUND_REMOVE)
                launch(Dispatchers.IO) {
                    flushPendingWorkouts()
                }
            } finally {
                endingWorkout.set(false)
            }
        }
    }

    private fun sendDisableWeightInternal(): Boolean {
        val sent = networkClient.sendDisableWeight()
        if (!sent) {
            _uiState.update {
                it.copy(weightOffError = "Watch offline — use Kiosk WEIGHT OFF!")
            }
        } else {
            _uiState.update { it.copy(weightOffError = null) }
        }
        return sent
    }

    private suspend fun flushPendingWorkouts() {
        val pending = store.loadPendingWorkouts()
        for (workout in pending) {
            syncClient.sendWorkoutToPhone(workout)
        }
    }

    private fun applyConfigInternal(config: WearConnectionConfig, persist: Boolean = true) {
        _uiState.update { it.copy(config = config) }
        if (persist) {
            lifecycleScope.launch(Dispatchers.IO) { store.saveConfig(config) }
        }
        if (config.isConfigured()) {
            networkClient.connect(config)
        } else {
            networkClient.disconnect("Not configured")
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Swonal Active Workout",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps heart rate streaming and Wear OS workout tracking active"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(metrics: WearExerciseMetrics, attachOngoing: Boolean): NotificationCompat.Builder {
        val launchIntent = Intent(this, WearMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val statusText = formatOngoingStatus(metrics)

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Swonal Workout")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pendingIntent)

        if (attachOngoing) {
            val ongoingStatus = Status.Builder().addTemplate(statusText).build()
            val ongoingActivity = OngoingActivity.Builder(applicationContext, NOTIFICATION_ID, builder)
                .setStaticIcon(android.R.drawable.ic_media_play)
                .setTouchIntent(pendingIntent)
                .setStatus(ongoingStatus)
                .build()
            ongoingActivity.apply(applicationContext)
        }
        return builder
    }

    private fun formatOngoingStatus(metrics: WearExerciseMetrics): String {
        val bpmText = metrics.liveBpm?.let { "$it BPM" } ?: "Tracking HR"
        return if (metrics.phase == WearWorkoutPhase.PAUSED) "Paused • $bpmText" else "Swonal • $bpmText"
    }

    private fun startForegroundWithOngoingActivity(metrics: WearExerciseMetrics): Boolean = runCatching {
        val notification = buildNotification(metrics, attachOngoing = true).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    }.onFailure { err ->
        Log.e(TAG, "Unable to start Health foreground service", err)
    }.getOrDefault(false)

    private fun updateOngoingNotificationThrottled(metrics: WearExerciseMetrics) {
        val now = System.currentTimeMillis()
        if (metrics.phase == lastOngoingPhase && now - lastOngoingUpdateMs < ONGOING_UPDATE_INTERVAL_MS) {
            return
        }
        lastOngoingUpdateMs = now
        lastOngoingPhase = metrics.phase

        val statusText = formatOngoingStatus(metrics)
        val recovered = OngoingActivity.recoverOngoingActivity(applicationContext)
        if (recovered != null) {
            recovered.update(applicationContext, Status.Builder().addTemplate(statusText).build())
        } else {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildNotification(metrics, attachOngoing = false).build())
        }
    }

    companion object {
        private const val TAG = "SwonalWorkoutService"
        private const val NOTIFICATION_CHANNEL_ID = "swonal_wear_workout"
        private const val NOTIFICATION_ID = 4201
        private const val HR_PUSH_INTERVAL_MS = 1_000L
        private const val ONGOING_UPDATE_INTERVAL_MS = 1_500L

        const val ACTION_START_WORKOUT = "com.swonal.wear.action.START_WORKOUT"
        const val ACTION_PAUSE_WORKOUT = "com.swonal.wear.action.PAUSE_WORKOUT"
        const val ACTION_RESUME_WORKOUT = "com.swonal.wear.action.RESUME_WORKOUT"
        const val ACTION_END_WORKOUT = "com.swonal.wear.action.END_WORKOUT"
        const val ACTION_DISABLE_WEIGHT = "com.swonal.wear.action.DISABLE_WEIGHT"
        const val ACTION_RECONNECT = "com.swonal.wear.action.RECONNECT"

        @Volatile
        private var activeInstance: SwonalWorkoutService? = null

        private val _uiState = MutableStateFlow(SwonalWearUiSnapshot())
        val uiState: StateFlow<SwonalWearUiSnapshot> = _uiState.asStateFlow()

        fun ensureRunning(context: Context) {
            val intent = Intent(context, SwonalWorkoutService::class.java)
            runCatching { context.startService(intent) }
        }

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, SwonalWorkoutService::class.java).apply {
                this.action = action
            }
            if (action == ACTION_START_WORKOUT) {
                runCatching { context.startForegroundService(intent) }
            } else {
                runCatching { context.startService(intent) }
            }
        }

        fun updateConfig(context: Context, config: WearConnectionConfig) {
            val instance = activeInstance
            if (instance != null) {
                instance.applyConfigInternal(config, persist = true)
            } else {
                _uiState.update { it.copy(config = config) }
                Thread {
                    WearSecureStore(context).saveConfig(config)
                    sendAction(context, ACTION_RECONNECT)
                }.start()
            }
        }

        /** Sends emergency WEIGHT OFF and returns `true` if immediately transmitted over WebSocket. */
        fun sendEmergencyWeightOff(context: Context): Boolean {
            val instance = activeInstance
            if (instance != null) {
                return instance.sendDisableWeightInternal()
            }
            _uiState.update { it.copy(weightOffError = "Watch offline — use Kiosk WEIGHT OFF!") }
            sendAction(context, ACTION_DISABLE_WEIGHT)
            return false
        }

        fun notifyConfigUpdated(config: WearConnectionConfig) {
            activeInstance?.applyConfigInternal(config, persist = false)
                ?: _uiState.update { it.copy(config = config) }
        }

        fun notifyWorkoutSynced(workoutId: String) {
            val instance = activeInstance
            if (instance != null) {
                instance.lifecycleScope.launch(Dispatchers.IO) {
                    instance.syncClient.deleteSyncedWorkoutDataItem(workoutId)
                    val remaining = instance.store.loadPendingWorkouts().size
                    _uiState.update { it.copy(pendingSyncCount = remaining) }
                }
            } else {
                _uiState.update { it.copy(pendingSyncCount = (it.pendingSyncCount - 1).coerceAtLeast(0)) }
            }
        }
    }
}
