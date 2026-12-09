package com.swonal.kiosk.achievements

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AwardWorkoutOfTest {

    private fun row(
        id: String,
        exercise: String = "bench",
        weight: Double = 50.0,
        reps: Int = 10,
        volume: Double = weight * reps,
        mode: String? = "standard",
        group: String? = "Chest",
        bodyweight: Boolean = false,
        pr: Boolean = false
    ) = AwardSetRow(id, exercise, weight, reps, volume, mode, group, bodyweight, pr)

    @Test
    fun `no rows is no workout`() {
        assertNull(awardWorkoutOf("s1", 1_000L, emptyList(), null))
    }

    @Test
    fun `totals add every row, 0-rep sets included`() {
        val w = awardWorkoutOf(
            "s1", 1_000L,
            listOf(
                row("a", weight = 60.0, reps = 8, volume = 480.0, pr = true),
                row("b", weight = 70.0, reps = 0, volume = 0.0),
                row("c", exercise = "row", weight = 40.5, reps = 12, volume = 486.0, group = "Back", pr = true)
            ),
            partnerJoinMs = 2_000L
        )!!
        assertEquals("s1", w.sessionId)
        assertEquals(1_000L, w.startMs)
        assertEquals(3, w.sets)
        assertEquals(20L, w.reps)
        assertEquals(966.0, w.volumeLb, 1e-9)
        assertEquals(2, w.prs)
        assertEquals(setOf("bench", "row"), w.exerciseIds)
        assertEquals(setOf<String?>("Chest", "Back"), w.catalogGroups)
        assertEquals(2_000L, w.partnerJoinMs)
    }

    @Test
    fun `heaviest skips bodyweight and 0-rep sets`() {
        val w = awardWorkoutOf(
            "s1", 0L,
            listOf(
                row("a", weight = 180.0, reps = 0),
                row("b", exercise = "pullup", weight = 250.0, reps = 5, bodyweight = true),
                row("c", weight = 95.5, reps = 1),
                row("d", weight = 90.0, reps = 6)
            ),
            null
        )!!
        assertEquals(95.5, w.heaviestLb)
        // A 0-rep set still counts for exercises, groups and modes.
        val onlyZero = awardWorkoutOf(
            "s2", 0L,
            listOf(row("a", exercise = "squat", weight = 180.0, reps = 0, mode = "Chains", group = "Legs")),
            null
        )!!
        assertNull(onlyZero.heaviestLb)
        assertEquals(setOf("squat"), onlyZero.exerciseIds)
        assertEquals(setOf<String?>("Legs"), onlyZero.catalogGroups)
        assertEquals(setOf("chains"), onlyZero.modes)
        assertNull(awardWorkoutOf("s3", 0L, listOf(row("a", weight = 120.0, bodyweight = true)), null)!!.heaviestLb)
    }

    @Test
    fun `modes are trimmed, lowercased and allowlisted`() {
        val w = awardWorkoutOf(
            "s1", 0L,
            listOf(
                row("a", mode = " ECCENTRIC "),
                row("b", mode = "Smart_Flex\t"),
                row("c", mode = "standard"),
                row("d", mode = "experimental_wave"),
                row("e", mode = null),
                row("f", mode = "smart flex"),
                row("g", mode = "eccentric")
            ),
            null
        )!!
        assertEquals(setOf("eccentric", "smart_flex"), w.modes)
    }

    @Test
    fun `a corrupt weight or volume row doesn't hide the rest of the workout`() {
        val w = awardWorkoutOf(
            "s1", 0L,
            listOf(
                row("a", weight = Double.NaN, reps = 5, volume = Double.NaN),
                row("b", weight = Double.POSITIVE_INFINITY, reps = 5, volume = Double.POSITIVE_INFINITY),
                row("c", weight = 150.0, reps = 5, volume = 750.0)
            ),
            null
        )!!
        assertEquals(150.0, w.heaviestLb)
        assertEquals(750.0, w.volumeLb, 1e-9)
        assertEquals(3, w.sets)
        assertEquals(15L, w.reps)
    }

    @Test
    fun `a null catalog group is kept for the engine to map to Other`() {
        val w = awardWorkoutOf("s1", 0L, listOf(row("a", group = null), row("b", group = "Arms")), null)!!
        assertEquals(setOf<String?>(null, "Arms"), w.catalogGroups)
    }
}
