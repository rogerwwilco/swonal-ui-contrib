package com.swonal.wear.companion.health

import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import com.swonal.wear.shared.CompletedWorkoutPayload
import com.swonal.wear.shared.VALID_BPM_RANGE
import java.time.Instant
import java.time.ZoneOffset

/**
 * Pure mapper converting a Swonal [CompletedWorkoutPayload] into idempotent Google Health Connect
 * records (`ExerciseSessionRecord`, chunked `HeartRateRecord`, and `TotalCaloriesBurnedRecord`).
 */
object HealthConnectRecordMapper {

    /** Maximum HeartRateRecord samples per record chunk to stay well within Health Connect binder limits. */
    const val MAX_SAMPLES_PER_RECORD = 500

    fun toHealthConnectRecords(
        payload: CompletedWorkoutPayload,
        zoneOffset: ZoneOffset = ZoneOffset.systemDefault().rules.getOffset(Instant.ofEpochMilli(payload.startedAtEpochMs))
    ): List<Record> {
        val startInstant = Instant.ofEpochMilli(payload.startedAtEpochMs)
        val endInstant = Instant.ofEpochMilli(payload.endedAtEpochMs.coerceAtLeast(payload.startedAtEpochMs + 1_000L))
        val baseId = payload.healthConnectClientRecordId()

        val records = mutableListOf<Record>()

        val watchDevice = Device(type = Device.TYPE_WATCH)

        // 1. Strength Training ExerciseSessionRecord
        records += ExerciseSessionRecord(
            startTime = startInstant,
            startZoneOffset = zoneOffset,
            endTime = endInstant,
            endZoneOffset = zoneOffset,
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING,
            title = payload.title.ifBlank { "Swonal Strength Training" },
            notes = payload.notes.takeIf { it.isNotBlank() },
            metadata = Metadata(
                clientRecordId = "$baseId-session",
                clientRecordVersion = 1L,
                device = watchDevice,
                recordingMethod = Metadata.RECORDING_METHOD_ACTIVELY_RECORDED
            )
        )

        // 2. HeartRateRecord(s) chunked for safe Health Connect IPC
        val validSamples = payload.hrSamples
            .asSequence()
            .filter { it.bpm in VALID_BPM_RANGE && it.epochMs in payload.startedAtEpochMs..endInstant.toEpochMilli() }
            .sortedBy { it.epochMs }
            .map { HeartRateRecord.Sample(time = Instant.ofEpochMilli(it.epochMs), beatsPerMinute = it.bpm.toLong()) }
            .toList()

        if (validSamples.isNotEmpty()) {
            validSamples.chunked(MAX_SAMPLES_PER_RECORD).forEachIndexed { idx, chunk ->
                val chunkStart = chunk.first().time
                val chunkEnd = chunk.last().time.let { last ->
                    if (last.isAfter(chunkStart)) last else chunkStart.plusMillis(1_000L)
                }
                records += HeartRateRecord(
                    startTime = chunkStart,
                    startZoneOffset = zoneOffset,
                    endTime = chunkEnd,
                    endZoneOffset = zoneOffset,
                    samples = chunk,
                    metadata = Metadata(
                        clientRecordId = "$baseId-hr-$idx",
                        clientRecordVersion = 1L,
                        device = watchDevice,
                        recordingMethod = Metadata.RECORDING_METHOD_ACTIVELY_RECORDED
                    )
                )
            }
        }

        // 3. TotalCaloriesBurnedRecord (only when finite & > 0 kcal reported by Wear OS Health Services)
        if (payload.totalCaloriesKcal.isFinite() && payload.totalCaloriesKcal > 0.0) {
            records += TotalCaloriesBurnedRecord(
                startTime = startInstant,
                startZoneOffset = zoneOffset,
                endTime = endInstant,
                endZoneOffset = zoneOffset,
                energy = Energy.kilocalories(payload.totalCaloriesKcal.coerceAtMost(10_000.0)),
                metadata = Metadata(
                    clientRecordId = "$baseId-kcal",
                    clientRecordVersion = 1L,
                    device = watchDevice,
                    recordingMethod = Metadata.RECORDING_METHOD_ACTIVELY_RECORDED
                )
            )
        }

        return records
    }
}
