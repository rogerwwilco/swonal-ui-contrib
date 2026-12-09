package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.db.achievements.LifterAwards
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.User
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

/**
 * The summary's awards card: its text ([awardsCardSections]), its time-limited load ([loadAwards]) and
 * what it shows once loaded ([awardsCardContent]).
 */
class AwardsSummaryTextTest {

    private val sessionId = "s-1"
    private val owner = User(id = "u-owner", name = "Sam", weightUnit = "LB")
    private val partner = User(id = "u-partner", name = "Alex", weightUnit = "KG")

    private val totalWeight = ladder(AwardId.TOTAL_WEIGHT, AwardCatalog.TOTAL_WEIGHT, tier = 2)
    private val heavyHitter = ladder(AwardId.HEAVY_HITTER, AwardCatalog.HEAVY_HITTER, tier = 2)
    private val strongWeek = EarnedAward(AwardId.STRONG_WEEK, tier = 3, threshold = null, points = 10,
        sessionId = sessionId, sessionStartMs = 1_000L, weekKey = 20_000L)

    private fun ladder(id: AwardId, l: AwardCatalog.Ladder, tier: Int) = EarnedAward(id, tier,
        threshold = l.thresholdOf(tier), points = l.pointsOf(tier)!!, sessionId = sessionId,
        sessionStartMs = 1_000L, weekKey = null)

    private fun lifter(userId: String, earned: List<EarnedAward>, score: Int = 500, streak: Int = 3) =
        LifterAwards(userId, earned, earned.sumOf { it.points }, score, HistoryCalendar.Streak(streak, streak + 2))

    @Test
    fun `a solo workout lists its awards with points, totals and streak, unnamed`() {
        val sections = awardsCardSections(
            listOf(lifter(owner.id, listOf(totalWeight, strongWeek), score = 1_250, streak = 3)),
            owner.id, listOf(owner), fallbackUnit = "KG"
        )
        assertEquals(1, sections.size)
        val s = sections.single()
        assertNull(s.name)
        assertEquals(listOf(AwardText.title(totalWeight, "LB"), AwardText.title(strongWeek, "LB")), s.awards.map { it.title })
        assertEquals(listOf(AwardText.pointsText(totalWeight.points), AwardText.pointsText(10)), s.awards.map { it.points })
        val gained = totalWeight.points + 10
        assertEquals("+$gained points · Score 1,250 after this workout", s.totals)
        assertEquals("3-week streak", s.streak)
        assertEquals("${AwardText.title(strongWeek, "LB")}, 10 points", s.awards[1].spoken)
    }

    @Test
    fun `each lifter's awards use their own weight unit`() {
        val sections = awardsCardSections(
            listOf(lifter(owner.id, listOf(heavyHitter)), lifter(partner.id, listOf(heavyHitter))),
            owner.id, listOf(owner, partner), fallbackUnit = "LB"
        )
        assertNotEquals(AwardText.title(heavyHitter, "LB"), AwardText.title(heavyHitter, "KG"))
        assertEquals(AwardText.title(heavyHitter, "LB"), sections[0].awards.single().title)
        assertEquals(AwardText.title(heavyHitter, "KG"), sections[1].awards.single().title)
    }

    @Test
    fun `with a partner every section is named, in the order given`() {
        val sections = awardsCardSections(
            listOf(lifter(owner.id, listOf(totalWeight)), lifter(partner.id, listOf(strongWeek))),
            owner.id, listOf(partner, owner), fallbackUnit = "LB"
        )
        assertEquals(listOf("Sam", "Alex"), sections.map { it.name })
    }

    @Test
    fun `an unknown partner is listed as Partner, in the fallback unit`() {
        val sections = awardsCardSections(
            listOf(lifter(owner.id, emptyList()), lifter("u-gone", listOf(totalWeight))),
            owner.id, listOf(owner), fallbackUnit = "KG"
        )
        assertEquals(1, sections.size)
        assertEquals(UNKNOWN_LIFTER_NAME, sections.single().name)
        assertEquals(AwardText.title(totalWeight, "KG"), sections.single().awards.single().title)
    }

    @Test
    fun `a partner with a blank profile name is listed as Partner`() {
        val blank = User(id = "u-blank", name = "  ")
        val sections = awardsCardSections(listOf(lifter(blank.id, listOf(strongWeek))), owner.id, listOf(owner, blank), "LB")
        assertEquals(UNKNOWN_LIFTER_NAME, sections.single().name)
    }

    @Test
    fun `an unknown owner listed beside a partner is still labelled`() {
        val sections = awardsCardSections(
            listOf(lifter(owner.id, listOf(totalWeight)), lifter(partner.id, listOf(strongWeek))),
            owner.id, listOf(partner), fallbackUnit = "LB"
        )
        assertEquals(listOf(UNKNOWN_OWNER_NAME, "Alex"), sections.map { it.name })
    }

    @Test
    fun `the owner is unnamed when only the owner earned something, even with a partner present`() {
        val sections = awardsCardSections(
            listOf(lifter(owner.id, listOf(totalWeight)), lifter(partner.id, emptyList())),
            owner.id, listOf(owner, partner), fallbackUnit = "LB"
        )
        assertEquals(1, sections.size)
        assertNull(sections.single().name)
    }

    @Test
    fun `nothing earned, or no lifters, gives no sections so the card stays hidden`() {
        assertTrue(awardsCardSections(emptyList(), owner.id, listOf(owner), "LB").isEmpty())
        assertTrue(awardsCardSections(
            listOf(lifter(owner.id, emptyList()), lifter(partner.id, emptyList())), owner.id, listOf(owner, partner), "LB"
        ).isEmpty())
    }

    @Test
    fun `no streak line without a streak, and one point is singular`() {
        val one = strongWeek.copy(points = 1)
        val s = awardsCardSections(listOf(lifter(owner.id, listOf(one), score = 1, streak = 0)), owner.id, listOf(owner), "LB").single()
        assertNull(s.streak)
        assertEquals("+1 point · Score 1 after this workout", s.totals)
        assertEquals("${AwardText.title(one, "LB")}, 1 point", s.awards.single().spoken)
    }

    @Test
    fun `numbers use ASCII digits and grouping whatever the device locale`() {
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar", "EG"))
            val big = LifterAwards(owner.id, listOf(totalWeight), pointsGained = 1_250, scoreAfter = 12_345,
                streak = HistoryCalendar.Streak(1_000, 1_000))
            val s = awardsCardSections(listOf(big), owner.id, listOf(owner), "LB").single()
            assertEquals("+1,250 points · Score 12,345 after this workout", s.totals)
            assertEquals("1,000-week streak", s.streak)
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun `the load returns what the read found within the limit`() = runTest {
        val found = listOf(lifter(owner.id, listOf(totalWeight)))
        val got = loadAwards(AwardsSummaryCard.LOAD_TIMEOUT_MS) {
            delay(AwardsSummaryCard.LOAD_TIMEOUT_MS - 1)
            found
        }
        assertEquals(found, got)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a read past the limit gives nothing, at the limit`() = runTest {
        val got = loadAwards(AwardsSummaryCard.LOAD_TIMEOUT_MS) { awaitCancellation() }
        assertTrue(got.isEmpty())
        assertEquals(AwardsSummaryCard.LOAD_TIMEOUT_MS, currentTime)
    }

    @Test
    fun `a failed read gives nothing`() = runTest {
        val got = loadAwards(AwardsSummaryCard.LOAD_TIMEOUT_MS) { throw IllegalStateException("db closed") }
        assertTrue(got.isEmpty())
    }

    @Test
    fun `cancellation is not swallowed`() = runTest {
        val thrown = try {
            loadAwards(AwardsSummaryCard.LOAD_TIMEOUT_MS) { throw CancellationException("view destroyed") }
            null
        } catch (e: CancellationException) {
            e
        }
        assertEquals("view destroyed", thrown?.message)
    }

    @Test
    fun `once loaded, the card is built from what was read while still wanted`() = runTest {
        val found = listOf(lifter(owner.id, listOf(totalWeight)))
        var builtFrom: List<LifterAwards>? = null
        val shown = awardsCardContent(AwardsSummaryCard.LOAD_TIMEOUT_MS, read = { found }, stillWanted = { true }) {
            builtFrom = it
            awardsCardSections(it, owner.id, listOf(owner), "LB")
        }
        assertEquals(found, builtFrom)
        assertEquals(listOf(AwardText.title(totalWeight, "LB")), shown.single().awards.map { it.title })
    }

    @Test
    fun `the view gone during the load shows nothing and builds nothing`() = runTest {
        var wanted = true
        var built = false
        val shown = awardsCardContent(
            AwardsSummaryCard.LOAD_TIMEOUT_MS,
            read = { wanted = false; listOf(lifter(owner.id, listOf(totalWeight))) },
            stillWanted = { wanted }
        ) { built = true; awardsCardSections(it, owner.id, listOf(owner), "LB") }
        assertTrue(shown.isEmpty())
        assertFalse(built)
    }

    @Test
    fun `a failed or timed-out load shows nothing`() = runTest {
        val failed = awardsCardContent(AwardsSummaryCard.LOAD_TIMEOUT_MS, read = { throw IllegalStateException() },
            stillWanted = { true }) { awardsCardSections(it, owner.id, listOf(owner), "LB") }
        val timedOut = awardsCardContent(AwardsSummaryCard.LOAD_TIMEOUT_MS, read = { awaitCancellation() },
            stillWanted = { true }) { awardsCardSections(it, owner.id, listOf(owner), "LB") }
        assertTrue(failed.isEmpty())
        assertTrue(timedOut.isEmpty())
    }
}
