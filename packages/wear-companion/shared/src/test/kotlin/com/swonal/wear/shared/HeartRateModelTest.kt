package com.swonal.wear.shared

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class HeartRateModelTest {

    @Test
    fun `default 190 max HR produces standard 5-zone bounds matching Kiosk`() {
        val zones = HeartRateZones.fromMaxHr(190)
        assertEquals(listOf(114, 133, 152, 171), zones.lowerBounds)
        assertEquals(1, zones.zone(100))
        assertEquals(2, zones.zone(114))
        assertEquals(3, zones.zone(140))
        assertEquals(4, zones.zone(160))
        assertEquals(5, zones.zone(175))
    }

    @Test
    fun `accumulator computes avg peak zone time and ignores stale gaps over 8 seconds`() {
        val zones = HeartRateZones.fromMaxHr(190)
        val acc = HeartRateSessionAccumulator(zones)

        acc.record(bpm = 120, epochMs = 1_000L) // Zone 2
        acc.record(bpm = 140, epochMs = 3_000L) // +2000ms in Z2
        acc.record(bpm = 160, epochMs = 5_000L) // +2000ms in Z3
        // Stale gap of 15s -> should NOT add to monitoredMs or zoneMs
        acc.record(bpm = 180, epochMs = 20_000L)
        acc.record(bpm = 175, epochMs = 22_000L) // +2000ms in Z5

        // Invalid BPMs are ignored
        acc.record(bpm = 10, epochMs = 23_000L)
        acc.record(bpm = 280, epochMs = 24_000L)

        val summary = acc.summary()
        assertNotNull(summary)
        assertEquals(5, summary!!.sampleCount)
        assertEquals(180, summary.peakBpm)
        assertEquals(155, summary.averageBpm)
        assertEquals(6_000L, summary.monitoredMs)
        assertEquals(listOf(0L, 2_000L, 2_000L, 0L, 2_000L), summary.zoneMs)
        assertEquals(5, acc.samplesSnapshot().size)
    }

    @Test
    fun `empty accumulator returns null summary`() {
        val acc = HeartRateSessionAccumulator()
        assertNull(acc.summary())
    }

    @Test
    fun `pause breaks gap accumulation, out-of-order timestamps ignored, cap enforced, and reset clears`() {
        val acc = HeartRateSessionAccumulator(HeartRateZones.fromMaxHr(190), maxStoredSamples = 3)
        acc.record(130, 1_000L)
        acc.record(135, 1_000L) // duplicate timestamp ignored
        acc.record(140, 500L)   // out-of-order timestamp ignored
        acc.record(140, 3_000L) // +2000ms
        acc.pause()
        acc.record(150, 5_000L) // after pause -> does NOT add 2000ms
        acc.record(155, 7_000L) // +2000ms (4th sample; stored capped at 3)

        val summary = acc.summary()!!
        assertEquals(4, summary.sampleCount)
        assertEquals(4_000L, summary.monitoredMs)
        assertEquals(3, acc.samplesSnapshot().size)

        acc.reset()
        assertNull(acc.summary())
        assertEquals(0, acc.samplesSnapshot().size)
    }
}
