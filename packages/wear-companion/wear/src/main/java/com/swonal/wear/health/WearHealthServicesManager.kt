package com.swonal.wear.health

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.concurrent.futures.await
import androidx.health.services.client.ExerciseUpdateCallback
import androidx.health.services.client.HealthServices
import androidx.health.services.client.data.Availability
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.DataTypeAvailability
import androidx.health.services.client.data.ExerciseConfig
import androidx.health.services.client.data.ExerciseLapSummary
import androidx.health.services.client.data.ExerciseState
import androidx.health.services.client.data.ExerciseTrackedStatus
import androidx.health.services.client.data.ExerciseType
import androidx.health.services.client.data.ExerciseUpdate
import com.swonal.wear.shared.VALID_BPM_RANGE
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

enum class WearWorkoutPhase {
    IDLE,
    PREPARING,
    ACTIVE,
    PAUSED,
    ENDING
}

data class WearExerciseMetrics(
    val phase: WearWorkoutPhase = WearWorkoutPhase.IDLE,
    val liveBpm: Int? = null,
    val hrAvailability: String = "Idle",
    val totalCaloriesKcal: Double = 0.0,
    val activeDurationMs: Long = 0L,
    val durationUpdatedEpochMs: Long = 0L,
    val startedAtEpochMs: Long = 0L,
    val lastSampleEpochMs: Long = 0L,
    val errorMessage: String? = null
)

/**
 * Integrates with Google Health Services on Wear OS (`ExerciseClient`) for hardware-accelerated
 * PPG heart-rate monitoring, calorie tracking, and Strength Training workout sessions on Pixel Watch.
 */
class WearHealthServicesManager(
    context: Context,
    private val onHeartRateSample: (bpm: Int, epochMs: Long) -> Unit = { _, _ -> },
    private val onExternalExerciseEnded: () -> Unit = {}
) {
    private val exerciseClient = HealthServices.getClient(context.applicationContext).exerciseClient

    private val _metrics = MutableStateFlow(WearExerciseMetrics())
    val metrics: StateFlow<WearExerciseMetrics> = _metrics.asStateFlow()

    @Volatile
    private var callbackRegistered = false
    @Volatile
    private var sessionStartMs = 0L
    @Volatile
    private var endingInternally = false

    private val updateCallback = object : ExerciseUpdateCallback {
        override fun onExerciseUpdateReceived(update: ExerciseUpdate) {
            val state = update.exerciseStateInfo.state
            val prevPhase = _metrics.value.phase
            val phase = when {
                state == ExerciseState.ACTIVE -> WearWorkoutPhase.ACTIVE
                state.isPaused -> WearWorkoutPhase.PAUSED
                state.isEnding -> WearWorkoutPhase.ENDING
                state.isEnded -> WearWorkoutPhase.IDLE
                else -> prevPhase
            }

            val now = System.currentTimeMillis()
            val bootEpochMs = now - SystemClock.elapsedRealtime()
            val latestMetrics = update.latestMetrics

            // Record every batched PPG sample with its true sensor timestamp from timeDurationFromBoot.
            val hrPoints = latestMetrics.getData(DataType.HEART_RATE_BPM)
                .sortedBy { it.timeDurationFromBoot }
            var latestBpm: Int? = null
            var latestSampleEpochMs: Long? = null
            for (point in hrPoints) {
                val bpm = point.value.roundToInt().takeIf { it in VALID_BPM_RANGE } ?: continue
                val sampleEpoch = (bootEpochMs + point.timeDurationFromBoot.toMillis())
                    .coerceIn(sessionStartMs.takeIf { it > 0L } ?: 0L, now)
                onHeartRateSample(bpm, sampleEpoch)
                latestBpm = bpm
                latestSampleEpochMs = sampleEpoch
            }

            val calories = latestMetrics.getData(DataType.CALORIES_TOTAL)?.total
                ?: _metrics.value.totalCaloriesKcal

            val activeDurationMs = update.activeDurationCheckpoint?.activeDuration?.toMillis()
                ?: if (sessionStartMs > 0L) (now - sessionStartMs).coerceAtLeast(0L) else 0L

            _metrics.update { current ->
                current.copy(
                    phase = phase,
                    liveBpm = latestBpm ?: current.liveBpm,
                    totalCaloriesKcal = calories,
                    activeDurationMs = activeDurationMs,
                    durationUpdatedEpochMs = now,
                    lastSampleEpochMs = latestSampleEpochMs ?: current.lastSampleEpochMs,
                    errorMessage = null
                )
            }

            // If Wear OS terminated the exercise externally (e.g., another fitness app took over),
            // notify the service to finalize and save the workout cleanly.
            if (state.isEnded && !endingInternally && prevPhase != WearWorkoutPhase.IDLE && prevPhase != WearWorkoutPhase.ENDING) {
                onExternalExerciseEnded()
            }
        }

        override fun onLapSummaryReceived(lapSummary: ExerciseLapSummary) {
            // Not used for strength sets; sets/reps come from Swonal Kiosk telemetry.
        }

        override fun onRegistered() {
            callbackRegistered = true
        }

        override fun onRegistrationFailed(throwable: Throwable) {
            callbackRegistered = false
            Log.w(TAG, "Exercise callback registration failed", throwable)
            _metrics.update {
                it.copy(errorMessage = "Health Services callback failed: ${throwable.message}")
            }
        }

        override fun onAvailabilityChanged(dataType: DataType<*, *>, availability: Availability) {
            if (dataType == DataType.HEART_RATE_BPM) {
                val label = when (availability) {
                    DataTypeAvailability.AVAILABLE -> "Sensor active"
                    DataTypeAvailability.ACQUIRING -> "Acquiring HR…"
                    DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY -> "Watch off wrist"
                    DataTypeAvailability.UNAVAILABLE -> "HR sensor unavailable"
                    else -> "Waiting for HR"
                }
                _metrics.update { current ->
                    current.copy(
                        hrAvailability = label,
                        liveBpm = if (availability == DataTypeAvailability.UNAVAILABLE_DEVICE_OFF_BODY) null else current.liveBpm
                    )
                }
            }
        }
    }

    /** Starts a Wear OS Health Services Strength Training workout session. */
    suspend fun startWorkout(): Result<Unit> = runCatching {
        endingInternally = false
        _metrics.value = WearExerciseMetrics(
            phase = WearWorkoutPhase.PREPARING,
            hrAvailability = "Starting Health Services…"
        )

        // Check if an exercise is already in progress on the watch.
        val currentInfo = runCatching { exerciseClient.getCurrentExerciseInfoAsync().await() }.getOrNull()
        when (currentInfo?.exerciseTrackedStatus) {
            ExerciseTrackedStatus.OWNED_EXERCISE_IN_PROGRESS -> {
                Log.i(TAG, "Ending lingering Swonal exercise before starting a new session")
                runCatching { exerciseClient.endExerciseAsync().await() }
            }
            ExerciseTrackedStatus.OTHER_APP_IN_PROGRESS -> {
                throw IllegalStateException("Another fitness app is currently tracking a workout on this watch.")
            }
        }

        val capabilities = exerciseClient.getCapabilitiesAsync().await()
        val exerciseType = when {
            ExerciseType.STRENGTH_TRAINING in capabilities.supportedExerciseTypes -> ExerciseType.STRENGTH_TRAINING
            ExerciseType.WEIGHTLIFTING in capabilities.supportedExerciseTypes -> ExerciseType.WEIGHTLIFTING
            else -> ExerciseType.WORKOUT
        }

        val typeCaps = capabilities.getExerciseTypeCapabilities(exerciseType)
        val dataTypes = buildSet {
            if (DataType.HEART_RATE_BPM in typeCaps.supportedDataTypes) {
                add(DataType.HEART_RATE_BPM)
            }
            if (DataType.CALORIES_TOTAL in typeCaps.supportedDataTypes) {
                add(DataType.CALORIES_TOTAL)
            }
        }

        val config = ExerciseConfig.builder(exerciseType)
            .setDataTypes(dataTypes)
            .setIsAutoPauseAndResumeEnabled(false)
            .setIsGpsEnabled(false)
            .build()

        if (!callbackRegistered) {
            exerciseClient.setUpdateCallback(updateCallback)
            callbackRegistered = true
        }

        val startMs = System.currentTimeMillis()
        sessionStartMs = startMs
        try {
            exerciseClient.startExerciseAsync(config).await()
        } catch (t: Throwable) {
            clearCallback()
            sessionStartMs = 0L
            throw t
        }

        _metrics.update {
            it.copy(
                phase = WearWorkoutPhase.ACTIVE,
                startedAtEpochMs = startMs,
                durationUpdatedEpochMs = startMs,
                hrAvailability = "Acquiring HR…",
                errorMessage = null
            )
        }
    }.onFailure { err ->
        Log.e(TAG, "Failed to start Health Services workout", err)
        _metrics.update {
            it.copy(
                phase = WearWorkoutPhase.IDLE,
                errorMessage = err.message ?: "Unable to start Health Services workout"
            )
        }
    }

    suspend fun pauseWorkout(): Result<Unit> = runCatching {
        exerciseClient.pauseExerciseAsync().await()
        _metrics.update { it.copy(phase = WearWorkoutPhase.PAUSED, durationUpdatedEpochMs = System.currentTimeMillis()) }
    }

    suspend fun resumeWorkout(): Result<Unit> = runCatching {
        exerciseClient.resumeExerciseAsync().await()
        _metrics.update { it.copy(phase = WearWorkoutPhase.ACTIVE, durationUpdatedEpochMs = System.currentTimeMillis()) }
    }

    suspend fun endWorkout(): Result<WearExerciseMetrics> = runCatching {
        endingInternally = true
        val snapshot = _metrics.value
        _metrics.value = snapshot.copy(phase = WearWorkoutPhase.ENDING)
        runCatching { exerciseClient.endExerciseAsync().await() }
        clearCallback()
        sessionStartMs = 0L
        _metrics.value = WearExerciseMetrics(phase = WearWorkoutPhase.IDLE)
        endingInternally = false
        snapshot
    }

    suspend fun clearCallback() {
        if (callbackRegistered) {
            runCatching { exerciseClient.clearUpdateCallbackAsync(updateCallback).await() }
            callbackRegistered = false
        }
    }

    fun clearCallbackNonBlocking() {
        if (callbackRegistered) {
            runCatching { exerciseClient.clearUpdateCallbackAsync(updateCallback) }
            callbackRegistered = false
        }
    }

    private companion object {
        const val TAG = "WearHealthServices"
    }
}
