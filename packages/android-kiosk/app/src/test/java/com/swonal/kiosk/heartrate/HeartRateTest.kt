package com.swonal.kiosk.heartrate

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HeartRateTest {

    @Test
    fun `decodes 8-bit and 16-bit BLE Heart Rate Measurement frames and contact flags`() {
        assertEquals(74, decodeHeartRateMeasurement(byteArrayOf(0x00, 74)))
        assertEquals(168, decodeHeartRateMeasurement(byteArrayOf(0x06, 168.toByte()))) // contact supported + detected
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0x04, 140.toByte()))) // contact supported, NOT detected
        assertEquals(205, decodeHeartRateMeasurement(byteArrayOf(0x01, 205.toByte(), 0x00))) // 16-bit format
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0x01, 100))) // truncated 16-bit
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0x00, 10))) // below 25 BPM
        assertNull(decodeHeartRateMeasurement(byteArrayOf(0x00, 255.toByte()))) // above 250 BPM
    }

    @Test
    fun `computes 5 training zones from Max HR and validates custom CSV bounds`() {
        val zones = HeartRateZones.fromMaxHr(190)
        assertEquals(listOf(114, 133, 152, 171), zones.lowerBounds)
        assertEquals(1, zones.zone(100))
        assertEquals(2, zones.zone(114))
        assertEquals(3, zones.zone(140))
        assertEquals(4, zones.zone(160))
        assertEquals(5, zones.zone(185))

        val parsed = HeartRateZones.parseCsvOrNull("110, 130, 150, 170")
        assertNotNull(parsed)
        assertEquals(listOf(110, 130, 150, 170), parsed?.lowerBounds)
        assertNull(HeartRateZones.parseCsvOrNull("150,140,160,170")) // non-ascending
        assertThrows(IllegalArgumentException::class.java) {
            HeartRateZones(listOf(120, 120, 140, 160))
        }
    }

    @Test
    fun `recorder excludes stale gaps, isolates profiles, and survives checkpoint restore`() {
        val zones = HeartRateZones(listOf(110, 130, 150, 170))
        var savedDraft: Map<String, HeartRateCheckpoint> = emptyMap()
        val recorder = HeartRateRecorder(persist = { savedDraft = it })

        recorder.record("sess-1", "user-a", zones, 120, 1_000L) // Z2
        recorder.record("sess-1", "user-a", zones, 140, 3_000L) // +2s in Z2
        recorder.record("sess-1", "user-a", zones, 160, 15_000L) // 12s gap (>8s) excluded
        recorder.record("sess-1", "user-a", zones, 165, 18_000L) // +3s in Z4
        // Different profile should not contaminate sess-1
        recorder.record("sess-1", "user-b", zones, 195, 20_000L)

        // Restore into a fresh recorder from checkpoint
        val restored = HeartRateRecorder(saved = savedDraft)
        val snap = restored.snapshot("sess-1")
        assertNotNull(snap)
        val (ownerId, summary) = snap!!
        assertEquals("user-a", ownerId)
        assertEquals(165, summary.peakBpm)
        assertEquals(4, summary.sampleCount)
        assertEquals(5_000L, summary.monitoredMs)
        assertEquals(listOf(0L, 2_000L, 0L, 3_000L, 0L), summary.zoneMs)
    }

    @Test
    fun `database persists heartRateSummary on session completion and preserves it across sync`() = runBlocking {
        val db = SwonalDatabase(dbPath = ":memory:")
        try {
            val user = db.createUser("Alex", "#38BDF8")
            val session = db.createSession(user.id, null)
            val summary = HeartRateSummary(
                averageBpm = 141,
                peakBpm = 172,
                sampleCount = 60,
                monitoredMs = 120_000L,
                zoneMs = listOf(10_000L, 30_000L, 50_000L, 25_000L, 5_000L),
                zones = HeartRateZones.fromMaxHr(190)
            )

            val completed = db.markSessionCompleted(session.id, heartRate = user.id to summary)
            assertNotNull(completed)
            assertEquals(141, completed?.heartRateSummary?.averageBpm)
            assertEquals(172, completed?.heartRateSummary?.peakBpm)

            val loaded = db.getSessionWithLogs(session.id)
            assertEquals(summary, loaded?.heartRateSummary)

            val dirty = db.collectSyncPushRequest()
            val syncedSess = dirty.sessions.firstOrNull { it.id == session.id }
            assertNotNull(syncedSess?.heartRateSummaryJson)
            assertEquals(
                summary,
                SwonalJson.decodeFromString<HeartRateSummary>(syncedSess!!.heartRateSummaryJson!!)
            )

            // Pulling the same session from an older server (heartRateSummaryJson = null) must preserve local summary
            db.applyPulledSync(
                SyncPullResponse(
                    sessions = listOf(syncedSess.copy(heartRateSummaryJson = null))
                )
            )
            val afterPull = db.getSessionWithLogs(session.id)
            assertEquals(summary, afterPull?.heartRateSummary)
        } finally {
            db.close()
        }
    }
}
