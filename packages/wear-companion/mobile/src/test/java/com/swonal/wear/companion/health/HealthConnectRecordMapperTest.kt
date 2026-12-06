package com.swonal.wear.companion.health

import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import com.swonal.wear.shared.CompletedWorkoutPayload
import com.swonal.wear.shared.HeartRateSample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneOffset

class HealthConnectRecordMapperTest {

    @Test
    fun `maps workout payload to idempotent ExerciseSession, chunked HeartRate, and Calories records`() {
        val start = 1_750_000_000_000L
        val samples = (0 until 620).map { idx ->
            HeartRateSample(epochMs = start + idx * 1_000L, bpm = 120 + (idx % 40))
        } + HeartRateSample(epochMs = start + 621_000L, bpm = 10) // invalid BPM filtered out

        val payload = CompletedWorkoutPayload(
            workoutId = "w-1",
            kioskSessionId = "kiosk-42",
            title = "Upper Body Push",
            startedAtEpochMs = start,
            endedAtEpochMs = start + 700_000L,
            totalCaloriesKcal = 245.5,
            averageBpm = 140,
            peakBpm = 159,
            totalReps = 48,
            totalVolumeLb = 3200.0,
            hrSamples = samples,
            notes = "48 reps • 3200 lb volume"
        )

        val records = HealthConnectRecordMapper.toHealthConnectRecords(payload, ZoneOffset.UTC)

        val sessions = records.filterIsInstance<ExerciseSessionRecord>()
        val hrRecords = records.filterIsInstance<HeartRateRecord>()
        val calRecords = records.filterIsInstance<TotalCaloriesBurnedRecord>()

        assertEquals(1, sessions.size)
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, sessions[0].exerciseType)
        assertEquals("Upper Body Push", sessions[0].title)
        assertEquals("swonal-workout-kiosk-42-session", sessions[0].metadata.clientRecordId)

        // 620 valid samples chunked by 500 => 2 HeartRateRecords (500 + 120)
        assertEquals(2, hrRecords.size)
        assertEquals(500, hrRecords[0].samples.size)
        assertEquals(120, hrRecords[1].samples.size)
        assertEquals("swonal-workout-kiosk-42-hr-0", hrRecords[0].metadata.clientRecordId)
        assertEquals("swonal-workout-kiosk-42-hr-1", hrRecords[1].metadata.clientRecordId)

        assertEquals(1, calRecords.size)
        assertEquals(245.5, calRecords[0].energy.inKilocalories, 0.01)
        assertEquals("swonal-workout-kiosk-42-kcal", calRecords[0].metadata.clientRecordId)
    }

    @Test
    fun `omits calories and HR records when zero or empty`() {
        val start = 1_750_000_000_000L
        val payload = CompletedWorkoutPayload(
            workoutId = "w-empty",
            startedAtEpochMs = start,
            endedAtEpochMs = start + 60_000L,
            totalCaloriesKcal = 0.0,
            hrSamples = emptyList()
        )
        val records = HealthConnectRecordMapper.toHealthConnectRecords(payload, ZoneOffset.UTC)
        assertEquals(1, records.size)
        assertTrue(records[0] is ExerciseSessionRecord)
        assertEquals("swonal-workout-w-empty-session", records[0].metadata.clientRecordId)
    }

    @Test
    fun `handles inverted end time, out-of-bounds HR samples, and NaN or negative calories safely`() {
        val start = 1_750_000_000_000L
        val payload = CompletedWorkoutPayload(
            workoutId = "w-edge",
            startedAtEpochMs = start,
            endedAtEpochMs = start - 5_000L, // inverted -> clamped to start + 1000ms
            totalCaloriesKcal = Double.NaN,
            hrSamples = listOf(
                HeartRateSample(epochMs = start - 10_000L, bpm = 130), // before start -> filtered
                HeartRateSample(epochMs = start + 500L, bpm = 140),    // valid
                HeartRateSample(epochMs = start + 500L, bpm = 142),    // duplicate timestamp -> valid
                HeartRateSample(epochMs = start + 99_000L, bpm = 150)  // after clamped end -> filtered
            )
        )
        val records = HealthConnectRecordMapper.toHealthConnectRecords(payload, ZoneOffset.UTC)
        val session = records.filterIsInstance<ExerciseSessionRecord>().single()
        val hr = records.filterIsInstance<HeartRateRecord>().single()
        val cals = records.filterIsInstance<TotalCaloriesBurnedRecord>()

        assertTrue(session.endTime.isAfter(session.startTime))
        assertEquals(2, hr.samples.size)
        assertTrue(hr.endTime.isAfter(hr.startTime))
        assertEquals(0, cals.size)
    }
}
