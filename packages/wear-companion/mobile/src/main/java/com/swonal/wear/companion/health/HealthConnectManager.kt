package com.swonal.wear.companion.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import com.swonal.wear.shared.CompletedWorkoutPayload

enum class HealthConnectAvailability {
    AVAILABLE,
    UPDATE_REQUIRED,
    UNAVAILABLE
}

/**
 * Manages Google Health Connect availability, runtime permissions, and idempotent batched writes.
 */
class HealthConnectManager(context: Context) {
    private val appContext = context.applicationContext

    fun availability(): HealthConnectAvailability = when (HealthConnectClient.getSdkStatus(appContext)) {
        HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.AVAILABLE
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthConnectAvailability.UPDATE_REQUIRED
        else -> HealthConnectAvailability.UNAVAILABLE
    }

    private fun clientOrNull(): HealthConnectClient? =
        if (availability() == HealthConnectAvailability.AVAILABLE) {
            HealthConnectClient.getOrCreate(appContext)
        } else {
            null
        }

    suspend fun hasAllPermissions(): Boolean {
        val client = clientOrNull() ?: return false
        val granted = client.permissionController.getGrantedPermissions()
        return granted.containsAll(REQUIRED_PERMISSIONS)
    }

    suspend fun writeCompletedWorkout(payload: CompletedWorkoutPayload): Result<Int> = runCatching {
        val client = clientOrNull()
            ?: throw IllegalStateException("Google Health Connect is not available on this phone")
        if (!hasAllPermissions()) {
            throw SecurityException("Health Connect permissions have not been granted yet")
        }
        val records = HealthConnectRecordMapper.toHealthConnectRecords(payload)
        // Insert in small batches (<= 2 records per Binder IPC) so chunked HeartRateRecords
        // never trigger TransactionTooLargeException on long workouts.
        for (batch in records.chunked(MAX_RECORDS_PER_IPC)) {
            client.insertRecords(batch)
        }
        records.size
    }

    companion object {
        private const val MAX_RECORDS_PER_IPC = 2

        val REQUIRED_PERMISSIONS: Set<String> = setOf(
            HealthPermission.getWritePermission(ExerciseSessionRecord::class),
            HealthPermission.getWritePermission(HeartRateRecord::class),
            HealthPermission.getWritePermission(TotalCaloriesBurnedRecord::class)
        )
    }
}
