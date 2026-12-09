package com.swonal.kiosk.achievements

import com.swonal.kiosk.model.Units
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AwardTextTest {

    private fun ladder(id: AwardId, tier: Int): EarnedAward {
        val l = AwardCatalog.LADDERS.first { it.id == id }
        return EarnedAward(id, tier, l.thresholdOf(tier), l.pointsOf(tier)!!, "s1", 0L, null)
    }

    private fun badge(id: AwardId, instance: Int) = EarnedAward(id, instance, null, AwardCatalog.badgePoints(id), "s1", 0L, null)

    @Test
    fun `every award has its agreed name and a rule`() {
        assertEquals(
            listOf(
                "Total weight", "Workouts", "Weekly streak", "PRs set", "Exercises tried", "Reps", "Heavy hitter",
                "PR haul", "Big day", "Work-in", "Full-body week", "Comeback", "Strong week", "Mode explorer"
            ),
            AwardId.entries.map { AwardText.name(it) }
        )
        for (id in AwardId.entries) assertTrue(AwardText.rule(id, "LB").isNotBlank(), "$id has no rule")
    }

    @Test
    fun `ladder titles and labels in lb`() {
        assertEquals("100,000 lb lifted", AwardText.title(ladder(AwardId.TOTAL_WEIGHT, 2), "LB"))
        assertEquals("6,000,000 lb lifted", AwardText.title(ladder(AwardId.TOTAL_WEIGHT, 7), "LB"))
        assertEquals("1 workout done", AwardText.title(ladder(AwardId.WORKOUTS, 1), "LB"))
        assertEquals("10 workouts done", AwardText.title(ladder(AwardId.WORKOUTS, 2), "LB"))
        assertEquals("4-week streak", AwardText.title(ladder(AwardId.WEEKLY_STREAK, 1), "LB"))
        assertEquals("78-week streak", AwardText.title(ladder(AwardId.WEEKLY_STREAK, 5), "LB"))
        assertEquals("10 PRs set", AwardText.title(ladder(AwardId.PRS_SET, 1), "LB"))
        assertEquals("5 exercises tried", AwardText.title(ladder(AwardId.EXERCISES_TRIED, 1), "LB"))
        assertEquals("1,000 reps", AwardText.title(ladder(AwardId.REPS, 1), "LB"))
        assertEquals("Heavy hitter: 150 lb", AwardText.title(ladder(AwardId.HEAVY_HITTER, 2), "LB"))

        assertEquals("100,000 lb", AwardText.tierLabel(ladder(AwardId.TOTAL_WEIGHT, 2), "LB"))
        assertEquals("1 workout", AwardText.tierLabel(ladder(AwardId.WORKOUTS, 1), "LB"))
        assertEquals("4 weeks", AwardText.tierLabel(ladder(AwardId.WEEKLY_STREAK, 1), "LB"))
        assertEquals("10 PRs", AwardText.tierLabel(ladder(AwardId.PRS_SET, 1), "LB"))
        assertEquals("5 exercises", AwardText.tierLabel(ladder(AwardId.EXERCISES_TRIED, 1), "LB"))
        assertEquals("50,000 reps", AwardText.tierLabel(ladder(AwardId.REPS, 3), "LB"))
        assertEquals("200 lb", AwardText.tierLabel(ladder(AwardId.HEAVY_HITTER, 3), "LB"))
    }

    @Test
    fun `kg labels for every weight tier`() {
        // Every fixed tier and the first endless repeat.
        val total = (1..AwardCatalog.TOTAL_WEIGHT.tierCount + 1).map { AwardText.tierLabel(ladder(AwardId.TOTAL_WEIGHT, it), "KG") }
        assertEquals(
            listOf("4,536 kg", "45,360 kg", "226,797 kg", "453,593 kg", "1,133,981 kg", "2,267,962 kg", "2,721,555 kg"),
            total
        )
        val heavy = (1..AwardCatalog.HEAVY_HITTER.tierCount).map { AwardText.tierLabel(ladder(AwardId.HEAVY_HITTER, it), "kg") }
        // 200 lb: 91 kg would earn it but is past the top of the kg dial (90.5), so the exact 90.7 kg.
        assertEquals(listOf("45.5 kg", "68 kg", "90.7 kg"), heavy)
        assertEquals("Heavy hitter: 90.7 kg", AwardText.title(ladder(AwardId.HEAVY_HITTER, 3), "KG"))
        assertEquals("45,360 kg lifted", AwardText.title(ladder(AwardId.TOTAL_WEIGHT, 2), "KG"))
        assertEquals("Heavy hitter: 68 kg", AwardText.title(ladder(AwardId.HEAVY_HITTER, 2), "KG"))
        assertEquals("Lift 4,536 kg in one workout", AwardText.rule(AwardId.BIG_DAY, "KG"))
        assertEquals("Lift 10,000 lb in one workout", AwardText.rule(AwardId.BIG_DAY, "LB"))
    }

    @Test
    fun `a kg label is never a value a kg lifter can reach without earning the award`() {
        // Whole-kg labels: one kg less is below the threshold (every fixed tier and the first endless one).
        for (tier in 1..AwardCatalog.TOTAL_WEIGHT.tierCount + 1) {
            val lb = AwardCatalog.TOTAL_WEIGHT.thresholdOf(tier)!!
            val kg = AwardText.weightLabel(lb, "KG").removeSuffix(" kg").replace(",", "").toLong()
            assertTrue(kg * Units.KG_TO_LB + AwardCatalog.EPS >= lb, "$kg kg doesn't reach $lb lb")
            assertTrue((kg - 1) * Units.KG_TO_LB < lb, "${kg - 1} kg already reaches $lb lb")
        }
        // Heavy hitter: the label logs at least the tier; no 0.5 kg dial value below it does.
        val machineMaxKg = Units.MAX_WEIGHT_LB * Units.LB_TO_KG
        for (tier in 1..AwardCatalog.HEAVY_HITTER.tierCount) {
            val lb = AwardCatalog.HEAVY_HITTER.thresholdOf(tier)!!
            val kg = AwardText.weightLabel(lb, "KG").removeSuffix(" kg").toDouble()
            assertTrue(kg <= machineMaxKg, "$kg kg is past the machine's maximum")
            assertTrue(Units.parseDisplayWeightToLb(kg, "KG") + AwardCatalog.EPS >= lb, "$kg kg doesn't log $lb lb")
            val dialBelow = Math.ceil(kg / 0.5) * 0.5 - 0.5
            assertTrue(Units.parseDisplayWeightToLb(dialBelow, "KG") < lb, "$dialBelow kg already logs $lb lb")
        }
    }

    @Test
    fun `badges show their count from the second time on`() {
        assertEquals("Strong week", AwardText.title(badge(AwardId.STRONG_WEEK, 1), "LB"))
        assertEquals("", AwardText.tierLabel(badge(AwardId.STRONG_WEEK, 1), "LB"))
        assertEquals("Strong week ×3", AwardText.title(badge(AwardId.STRONG_WEEK, 3), "LB"))
        assertEquals("×3", AwardText.tierLabel(badge(AwardId.STRONG_WEEK, 3), "LB"))
        assertEquals("Mode explorer", AwardText.title(badge(AwardId.MODE_EXPLORER, 1), "KG"))
    }

    @Test
    fun `badge rules come from the catalog numbers`() {
        assertEquals("Set 3 PRs in one workout", AwardText.rule(AwardId.PR_HAUL, "LB"))
        assertEquals("Share 10 workouts with another lifter", AwardText.rule(AwardId.WORK_IN, "LB"))
        assertEquals(
            "Train every muscle group in one week: Chest, Back, Shoulders, Arms, Core, Legs (squat) and Legs (hinge)",
            AwardText.rule(AwardId.FULL_BODY_WEEK, "LB")
        )
        assertEquals("Work out again after 4 or more weeks in a row without a workout", AwardText.rule(AwardId.COMEBACK, "LB"))
        assertEquals("Work out on 2 different days in one week", AwardText.rule(AwardId.STRONG_WEEK, "LB"))
        assertEquals(
            "Do a set in each mode: Eccentric, Chains, Smart Flex, Spotter and Burnout",
            AwardText.rule(AwardId.MODE_EXPLORER, "LB")
        )
    }

    @Test
    fun `points read as plus N pts`() {
        assertEquals("+25 pts", AwardText.pointsText(25))
        assertEquals("+1,250 pts", AwardText.pointsText(1250))
    }
}
