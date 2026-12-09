package com.swonal.kiosk.ui.history

import com.swonal.kiosk.ui.history.PrCelebration.Award
import com.swonal.kiosk.ui.history.PrCelebration.AwardLine
import com.swonal.kiosk.ui.history.PrCelebration.AwardSummary
import com.swonal.kiosk.ui.history.PrCelebration.Celebrate
import com.swonal.kiosk.ui.history.PrCelebration.Event
import com.swonal.kiosk.ui.history.PrCelebration.FirstTime
import com.swonal.kiosk.ui.history.PrCelebration.Style
import com.swonal.kiosk.ui.history.PrCelebration.UpdateAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Award celebrations (achievements design §5 A2): the pure decisions the overlay draws from. */
class PrCelebrationAwardsTest {

    private val pr = Celebrate("New PR!", "Bench Press · 110 lb × 8 · +10 lb", "#FF007A", key = "set-1")
    private val first = FirstTime("First time! Bench Press", "#FF007A", key = "set-1")

    private fun award(
        title: String = "10 workouts",
        points: Int = 25,
        more: Int = 0,
        from: Int = 100,
        to: Int = 125,
        big: Boolean = true,
        lifter: String? = null,
        key: String? = "set-1"
    ) = Award(title, points, more, from, to, big, lifter, "#FF007A", key)

    // ---- withAwards ----

    @Test
    fun `no awards leaves the PR event exactly as it was`() {
        assertSame(pr, PrCelebration.withAwards(pr, emptyList(), 0, 0, null, null, "set-1"))
        assertSame(first, PrCelebration.withAwards(first, emptyList(), 0, 0, null, null, "set-1"))
        assertNull(PrCelebration.withAwards(null, emptyList(), 0, 0, null, null, "set-1"))
    }

    @Test
    fun `a PR gains an award line for the biggest award and keeps its key`() {
        val ev = PrCelebration.withAwards(
            pr, listOf(AwardLine("Strong week", 10), AwardLine("50 PRs set", 75)), 100, 185, "Alex", "#00FF00", "other"
        ) as Celebrate
        assertEquals("Award unlocked: 50 PRs set · +75 pts · +1 more", ev.awardLine)
        assertEquals("set-1", ev.key)
        assertEquals(pr.headline, ev.headline)
        assertEquals(pr.detail, ev.detail)
        assertEquals(pr.accentHex, ev.accentHex)
    }

    @Test
    fun `a PR without a key takes the given key`() {
        val unkeyed = pr.copy(key = null)
        val ev = PrCelebration.withAwards(unkeyed, listOf(AwardLine("Big day", 5)), 0, 5, null, null, "set-9") as Celebrate
        assertEquals("set-9", ev.key)
        assertEquals("Award unlocked: Big day · +5 pts", ev.awardLine)
    }

    @Test
    fun `an ordinary set gets the award card`() {
        val ev = PrCelebration.withAwards(
            null, listOf(AwardLine("10 workouts", 25)), 100, 125, null, "#00FF00", "set-1"
        )
        assertEquals(Award("10 workouts", 25, 0, 100, 125, true, null, "#00FF00", "set-1"), ev)
    }

    @Test
    fun `the earlier event's key wins on the award card too`() {
        val ev = PrCelebration.withAwards(first, listOf(AwardLine("Big day", 5)), 0, 5, null, "#00FF00", "other")
        assertEquals("set-1", ev?.key)
        assertEquals("#00FF00", ev?.accentHex)
    }

    @Test
    fun `a first-time set that earns an award shows the award card (D8)`() {
        val ev = PrCelebration.withAwards(first, listOf(AwardLine("5 exercises tried", 10)), 40, 50, null, null, null) as Award
        assertEquals("5 exercises tried", ev.title)
        assertEquals(false, ev.big)
        // The first-time note's accent and key carry over when none are given.
        assertEquals("#FF007A", ev.accentHex)
        assertEquals("set-1", ev.key)
    }

    @Test
    fun `size follows the top award's points`() {
        fun big(points: Int) = (PrCelebration.withAwards(null, listOf(AwardLine("x", points)), 0, points, null, null, "k") as Award).big
        assertEquals(true, big(25))
        assertEquals(true, big(250))
        assertEquals(false, big(24))
        assertEquals(false, big(5))
        // Several small ones stay small: size is by the biggest award, not the sum.
        val sum = PrCelebration.withAwards(
            null, listOf(AwardLine("Strong week", 10), AwardLine("Full-body week", 15)), 0, 25, null, null, "k"
        ) as Award
        assertEquals(false, sum.big)
        assertEquals("Full-body week", sum.title)
    }

    @Test
    fun `awards are ordered by points and ties keep their order`() {
        val ev = PrCelebration.withAwards(
            null,
            listOf(AwardLine("Big day", 5), AwardLine("Comeback", 25), AwardLine("10 workouts", 25), AwardLine("PR haul", 15)),
            0, 70, null, null, "k"
        ) as Award
        assertEquals("Comeback", ev.title)
        assertEquals(3, ev.moreCount)
        assertEquals("Comeback · +25 pts · +3 more", ev.detail)
    }

    @Test
    fun `partner mode names the lifter and blank names are dropped`() {
        val named = PrCelebration.withAwards(null, listOf(AwardLine("Big day", 5)), 0, 5, " Alex ", null, "k") as Award
        assertEquals("Alex", named.lifterName)
        assertEquals("Alex: Award unlocked", named.headline)
        val blank = PrCelebration.withAwards(null, listOf(AwardLine("Big day", 5)), 0, 5, "  ", null, "k") as Award
        assertNull(blank.lifterName)
        assertEquals("Award unlocked", blank.headline)
    }

    // ---- text ----

    @Test
    fun `award announcements`() {
        assertEquals("Award unlocked: 10 workouts, plus 25 points. Score 125.", award().announcement)
        assertEquals(
            "Award unlocked: 100,000 lb lifted, plus 75 points, and 2 more awards. Score 1,250.",
            award(title = "100,000 lb lifted", points = 75, more = 2, to = 1250).announcement
        )
        assertEquals(
            "Award unlocked for Alex: Big day, plus 5 points, and 1 more award. Score 30.",
            award(title = "Big day", points = 5, more = 1, to = 30, big = false, lifter = "Alex").announcement
        )
        assertEquals("Award unlocked: x, plus 1 point. Score 1.", award(title = "x", points = 1, to = 1).announcement)
    }

    @Test
    fun `PR announcement includes the award line only when there is one`() {
        assertEquals("New PR! Bench Press · 110 lb × 8 · +10 lb", pr.announcement)
        assertEquals(
            "New PR! Bench Press · 110 lb × 8 · +10 lb. Award unlocked: Big day · +5 pts",
            pr.copy(award = AwardSummary("Big day", 5, 0)).announcement
        )
    }

    @Test
    fun `an in-place update announces only the new award line`() {
        val withLine = pr.copy(award = AwardSummary("Big day", 5, 0))
        assertEquals("Award unlocked: Big day · +5 pts", PrCelebration.updateAnnouncement(withLine))
        assertEquals(award().announcement, PrCelebration.updateAnnouncement(award()))
        assertEquals(pr.announcement, PrCelebration.updateAnnouncement(pr))
    }

    @Test
    fun `points and score text`() {
        assertEquals("+25 pts", PrCelebration.pointsText(25))
        assertEquals("+1 pt", PrCelebration.pointsText(1))
        assertEquals("Score 0", PrCelebration.scoreText(0))
        assertEquals("Score 999", PrCelebration.scoreText(999))
        assertEquals("Score 1,000", PrCelebration.scoreText(1000))
        assertEquals("Score 12,345,678", PrCelebration.scoreText(12_345_678))
        assertEquals("Score -1,250", PrCelebration.scoreText(-1250))
        assertEquals("Score 2,147,483,647", PrCelebration.scoreText(Int.MAX_VALUE))
        assertEquals("Score -2,147,483,648", PrCelebration.scoreText(Int.MIN_VALUE))
    }

    @Test
    fun `the score buffer is rewritten in place`() {
        val buf = CharArray(PrCelebration.SCORE_BUFFER_CHARS)
        val a = PrCelebration.writeScore(1_250, buf)
        assertEquals("Score 1,250", String(buf, a, buf.size - a))
        val b = PrCelebration.writeScore(7, buf)
        assertEquals("Score 7", String(buf, b, buf.size - b))
    }

    @Test
    fun `the score counts up and ends exactly on the new score`() {
        assertEquals(100, PrCelebration.countedScore(100, 175, -0.5f))
        assertEquals(100, PrCelebration.countedScore(100, 175, 0f))
        val mid = PrCelebration.countedScore(100, 175, 0.5f)
        assertTrue(mid in 101..174, "mid-count $mid")
        assertEquals(175, PrCelebration.countedScore(100, 175, 1f))
        assertEquals(175, PrCelebration.countedScore(100, 175, 3f))
        // Never runs backwards while counting up.
        var last = 100
        for (i in 0..100) {
            val v = PrCelebration.countedScore(100, 175, i / 100f)
            assertTrue(v >= last)
            last = v
        }
    }

    @Test
    fun `the medal raster covers the pop's overshoot`() {
        // OvershootInterpolator(T): (t-1)²((T+1)(t-1)+T)+1. Sample its maximum over the pop.
        val t = PrCelebration.POP_TENSION
        var peak = 0f
        for (i in 0..10_000) {
            val u = i / 10_000f - 1f
            peak = maxOf(peak, u * u * ((t + 1f) * u + t) + 1f)
        }
        assertEquals(1.154f, peak, 0.002f)
        assertTrue(peak <= PrCelebration.MEDAL_RASTER_SCALE)
    }

    @Test
    fun `award summaries split into a title and a suffix that recompose to the shown text`() {
        val withMore = AwardSummary("100,000 lb lifted", 75, 2)
        assertEquals(" · +75 pts · +2 more", withMore.suffix)
        assertEquals("100,000 lb lifted · +75 pts · +2 more", withMore.text)
        assertEquals(withMore.title + withMore.suffix, withMore.text)
        val single = AwardSummary("Big day", 1, 0)
        assertEquals(" · +1 pt", single.suffix)
        // The PR card's line and the award card's detail are built from the same parts.
        val ev = PrCelebration.withAwards(
            pr, listOf(AwardLine("Strong week", 10), AwardLine("100,000 lb lifted", 75), AwardLine("x", 5)), 0, 90, null, null, null
        ) as Celebrate
        assertEquals(withMore, ev.award)
        assertEquals(PrCelebration.AWARD_LINE_PREFIX + withMore.title + withMore.suffix, ev.awardLine)
        val card = award(title = "100,000 lb lifted", points = 75, more = 2)
        assertEquals(withMore, card.summary)
        assertEquals(card.summary.title + card.summary.suffix, card.detail)
    }

    @Test
    fun `a fresh layout centers the block in the band, never above its margin`() {
        // Band 0..1000, margin 8, block 300: centered at 350.
        assertEquals(350f, PrCelebration.blockTop(0f, 1000f, 8f, 300f))
        // Taller than the band: pinned under the top margin.
        assertEquals(508f, PrCelebration.blockTop(500f, 700f, 8f, 300f))
    }

    @Test
    fun `an in-place update keeps the block while it fits the band`() {
        assertEquals(200f, PrCelebration.blockTop(0f, 1000f, 8f, 300f, anchorTop = 200f))
        // Exactly at both margins still fits.
        assertEquals(8f, PrCelebration.blockTop(0f, 1000f, 8f, 300f, anchorTop = 8f))
        assertEquals(692f, PrCelebration.blockTop(0f, 1000f, 8f, 300f, anchorTop = 692f))
    }

    @Test
    fun `an in-place update re-places a block the band no longer holds`() {
        // The taller card overflows the band's bottom: placed afresh (centered).
        assertEquals(350f, PrCelebration.blockTop(0f, 1000f, 8f, 300f, anchorTop = 693f))
        // A keep-clear view now covers the band's top (e.g. the rest timer appeared above): re-placed below it.
        assertEquals(850f, PrCelebration.blockTop(400f, 1600f, 8f, 300f, anchorTop = 200f))
        // The band moved entirely (the block's old place is now under the dial).
        assertEquals(1450f, PrCelebration.blockTop(1200f, 2000f, 8f, 300f, anchorTop = 300f))
    }

    // ---- styles and keyed updates ----

    @Test
    fun `every event kind has its own style and duration`() {
        val events: List<Pair<Event, Style>> = listOf(
            pr to Style.PR,
            pr.copy(award = AwardSummary("x", 5, 0)) to Style.PR,
            first to Style.FIRST_TIME,
            award(big = true) to Style.AWARD_BIG,
            award(big = false) to Style.AWARD_SMALL
        )
        for ((ev, style) in events) assertEquals(style, PrCelebration.styleOf(ev))
        assertEquals(PrCelebration.CELEBRATE_DURATION_MS, PrCelebration.durationOf(Style.PR))
        assertEquals(PrCelebration.FIRST_TIME_DURATION_MS, PrCelebration.durationOf(Style.FIRST_TIME))
        assertEquals(3000L, PrCelebration.durationOf(Style.AWARD_BIG))
        assertEquals(1800L, PrCelebration.durationOf(Style.AWARD_SMALL))
    }

    @Test
    fun `withKey sets the key on every event kind and keys default to null`() {
        val unkeyed: List<Event> = listOf(
            Celebrate("New PR!", "x", null),
            FirstTime("First time! x", null),
            Award("x", 5, 0, 0, 5, false, null, null)
        )
        for (ev in unkeyed) {
            assertNull(ev.key)
            val keyed = ev.withKey("set-7")
            assertEquals("set-7", keyed.key)
            assertEquals(ev.announcement, keyed.announcement)
            assertEquals(ev.accentHex, keyed.accentHex)
            assertEquals(ev::class, keyed::class)
            assertNull(keyed.withKey(null).key)
        }
    }

    @Test
    fun `null keys always show a fresh celebration, as before`() {
        val unkeyed = pr.copy(key = null)
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction(null, false, null, unkeyed))
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction(null, true, Style.PR, unkeyed))
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction("set-1", true, Style.PR, unkeyed))
    }

    @Test
    fun `a new key shows a fresh celebration`() {
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction(null, true, Style.PR, pr))
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction("set-0", true, Style.PR, pr))
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction("set-0", false, null, pr))
    }

    @Test
    fun `the same key updates in place while playing in the same style`() {
        val withLine = pr.copy(award = AwardSummary("x", 5, 0))
        assertEquals(UpdateAction.UPDATE_IN_PLACE, PrCelebration.updateAction("set-1", true, Style.PR, withLine))
        assertEquals(UpdateAction.UPDATE_IN_PLACE, PrCelebration.updateAction("set-1", true, Style.AWARD_BIG, award()))
    }

    @Test
    fun `the same key in another style shows the new event, playing or not`() {
        // A first-time note's set earned an award: the award card shows (D8), even if the note ended
        // or was tapped away before the awards check reported.
        for (playing in listOf(true, false)) {
            assertEquals(UpdateAction.SHOW, PrCelebration.updateAction("set-1", playing, Style.FIRST_TIME, award()))
            assertEquals(UpdateAction.SHOW, PrCelebration.updateAction("set-1", playing, Style.FIRST_TIME, award(big = false)))
        }
    }

    @Test
    fun `a late update for a set whose celebration was replaced is dropped`() {
        // Set 1's PR was replaced by set 2's; set 1's award line must not replay set 1's card over it.
        val late = pr.copy(award = AwardSummary("x", 5, 0))
        assertEquals(UpdateAction.DROP, PrCelebration.updateAction("set-2", true, Style.PR, late, listOf("set-1")))
        assertEquals(UpdateAction.DROP, PrCelebration.updateAction(null, false, null, award(), listOf("set-0", "set-1")))
        // A key never shown is new.
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction("set-2", true, Style.PR, late, listOf("set-0")))
        // The last key's rules are unchanged by the history.
        assertEquals(UpdateAction.UPDATE_IN_PLACE, PrCelebration.updateAction("set-1", true, Style.PR, late, listOf("set-0")))
        // Null keys ignore it.
        assertEquals(UpdateAction.SHOW, PrCelebration.updateAction("set-2", true, Style.PR, late.copy(key = null), listOf("set-1")))
    }

    @Test
    fun `the same key after its celebration ended is dropped`() {
        val withLine = pr.copy(award = AwardSummary("x", 5, 0))
        assertEquals(UpdateAction.DROP, PrCelebration.updateAction("set-1", false, Style.PR, withLine))
        assertEquals(UpdateAction.DROP, PrCelebration.updateAction("set-1", false, Style.AWARD_BIG, award()))
        assertEquals(UpdateAction.DROP, PrCelebration.updateAction("set-1", false, Style.AWARD_SMALL, award(big = false)))
    }

    @Test
    fun `replaced keys are remembered, oldest dropped first`() {
        val earlier = ArrayDeque<String>()
        var last: String? = null
        for (k in listOf("a", "b", "c", "d")) last = PrCelebration.rememberKey(earlier, last, k, limit = 2)
        assertEquals("d", last)
        assertEquals(listOf("b", "c"), earlier.toList())
        // The same key again (a restart in another style) is not "replaced".
        last = PrCelebration.rememberKey(earlier, last, "d", limit = 2)
        assertEquals(listOf("b", "c"), earlier.toList())
        // An unkeyed show replaces the last key; the null itself is never remembered.
        last = PrCelebration.rememberKey(earlier, last, null, limit = 2)
        assertNull(last)
        assertEquals(listOf("c", "d"), earlier.toList())
        last = PrCelebration.rememberKey(earlier, last, "e", limit = 2)
        assertEquals(listOf("c", "d"), earlier.toList())
        // A key replaced again moves to the newest end instead of appearing twice.
        PrCelebration.rememberKey(earlier, "c", "f", limit = 3)
        assertEquals(listOf("d", "c"), earlier.toList())
    }

    @Test
    fun `an in-place line stays readable before the fade`() {
        // Early in a 3 s PR card: long enough already.
        assertNull(PrCelebration.extendedDurationMs(500f, 3000L, 1200f, 400f))
        assertNull(PrCelebration.extendedDurationMs(1400f, 3000L, 1200f, 400f))
        // Later: extended so the line shows 1.2 s before the 0.4 s fade.
        assertEquals(3001L, PrCelebration.extendedDurationMs(1400.5f, 3000L, 1200f, 400f))
        assertEquals(4100L, PrCelebration.extendedDurationMs(2500f, 3000L, 1200f, 400f))
    }
}
