package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.history.HistoryCalendar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Locale

/** The Lifetime tab's award line: its text (the award score, History's longest streak), and no line for a failed read. */
class LifetimeAwardsLineTest {

    /** An award state with [score]; its own streak ([awardLongest]) is never what the line shows. */
    private fun state(score: Int, awardLongest: Int = 0) = AwardState(
        earned = emptyList(), progress = emptyList(), score = score,
        streak = HistoryCalendar.Streak(current = 0, longest = awardLongest),
        thisWeekHasWorkout = false, strongWeekDaysThisWeek = 0, fullBodyGroupsThisWeek = emptySet(),
        modesUsed = emptySet(), partnerWorkouts = 0
    )

    @Test
    fun `a failed read gives no line`() {
        assertNull(lifetimeAwardsText(null, longestStreakWeeks = 3))
    }

    @Test
    fun `score and longest streak, grouped, plural weeks`() {
        val t = lifetimeAwardsText(state(score = 12_345), longestStreakWeeks = 12)!!
        assertEquals("Award score", t.label)
        assertEquals("12,345 · longest streak 12 weeks", t.value)
        assertEquals("Award score 12,345 · longest streak 12 weeks", t.full)
        assertEquals("Award score 12,345, longest streak 12 weeks", t.spoken)
    }

    @Test
    fun `one week is singular`() {
        assertEquals("25 · longest streak 1 week", lifetimeAwardsText(state(score = 25), longestStreakWeeks = 1)!!.value)
    }

    @Test
    fun `nothing counted yet gives no line`() {
        assertNull(lifetimeAwardsText(state(score = 0), longestStreakWeeks = 0))
    }

    @Test
    fun `a streak without points still shows, and points without a streak read zero plural weeks`() {
        assertEquals("0 · longest streak 2 weeks", lifetimeAwardsText(state(score = 0), longestStreakWeeks = 2)!!.value)
        assertEquals("10 · longest streak 0 weeks", lifetimeAwardsText(state(score = 10), longestStreakWeeks = 0)!!.value)
    }

    @Test
    fun `the streak is History's, not the award reads'`() {
        // A workout dated before 1970 counts in History's streak (the tab's tile) but not in the award reads.
        assertEquals("40 · longest streak 2 weeks", lifetimeAwardsText(state(score = 40, awardLongest = 1), longestStreakWeeks = 2)!!.value)
        // No points and no History streak: no line, whatever the award reads' streak.
        assertNull(lifetimeAwardsText(state(score = 0, awardLongest = 3), longestStreakWeeks = 0))
    }

    @Test
    fun `a long streak is grouped too`() {
        assertEquals("1,000 · longest streak 1,040 weeks", lifetimeAwardsText(state(score = 1_000), longestStreakWeeks = 1_040)!!.value)
    }

    @Test
    fun `numbers use ASCII digits and grouping whatever the device locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar", "EG"))
            assertEquals("1,250 · longest streak 52 weeks", lifetimeAwardsText(state(score = 1_250), longestStreakWeeks = 52)!!.value)
        } finally {
            Locale.setDefault(saved)
        }
    }
}
