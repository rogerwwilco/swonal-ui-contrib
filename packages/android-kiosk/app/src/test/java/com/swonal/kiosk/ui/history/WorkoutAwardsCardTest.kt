package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.db.achievements.LifterAwards
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.User
import com.swonal.kiosk.ui.dialogs.AwardsSummaryCard
import com.swonal.kiosk.ui.dialogs.awardsCardContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch

/** Workout detail's awards card: whose awards it lists, its text, and when it stays hidden. */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkoutAwardsCardTest {

    private val sessionId = "s-partner"
    private val owner = User(id = "u-owner", name = "Sam", weightUnit = "LB")
    private val partner = User(id = "u-partner", name = "Alex", weightUnit = "KG")
    private val users = listOf(owner, partner)

    private val heavyHitter = EarnedAward(AwardId.HEAVY_HITTER, tier = 2, threshold = AwardCatalog.HEAVY_HITTER.thresholdOf(2),
        points = AwardCatalog.HEAVY_HITTER.pointsOf(2)!!, sessionId = sessionId, sessionStartMs = 1_700_000_000_000L, weekKey = null)
    private val strongWeek = EarnedAward(AwardId.STRONG_WEEK, tier = 3, threshold = null, points = 10,
        sessionId = sessionId, sessionStartMs = 1_700_000_000_000L, weekKey = 19_670L)
    private val workIn = EarnedAward(AwardId.WORK_IN, tier = 1, threshold = null, points = 50,
        sessionId = sessionId, sessionStartMs = 1_700_000_000_000L, weekKey = null)

    /** A partner workout in which both lifters earned something, the owner listed first (as the query does). */
    private val both = listOf(
        LifterAwards(owner.id, listOf(heavyHitter, strongWeek), heavyHitter.points + 10, scoreAfter = 1_250,
            streak = HistoryCalendar.Streak(current = 3, longest = 5)),
        LifterAwards(partner.id, listOf(workIn), pointsGained = 50, scoreAfter = 400,
            streak = HistoryCalendar.Streak(current = 1, longest = 1))
    )

    @Test
    fun `the owner's page of a partner workout lists only the owner's awards, unnamed`() {
        val s = workoutAwardsSections(both, owner.id, users, fallbackUnit = "KG").single()
        assertNull(s.name)
        assertEquals(listOf(AwardText.title(heavyHitter, "LB"), AwardText.title(strongWeek, "LB")), s.awards.map { it.title })
        assertEquals("+${heavyHitter.points + 10} points · Score 1,250 after this workout", s.totals)
        assertEquals("3-week streak", s.streak)
    }

    @Test
    fun `the partner's page of the same workout lists only the partner's awards, in their unit, unnamed`() {
        val s = workoutAwardsSections(both, partner.id, users, fallbackUnit = "LB").single()
        assertNull(s.name)
        assertEquals(listOf(AwardText.title(workIn, "KG")), s.awards.map { it.title })
        assertEquals("+50 points · Score 400 after this workout", s.totals)
        assertEquals("1-week streak", s.streak)
    }

    @Test
    fun `nothing earned by this lifter hides the card, even when the partner earned something`() {
        val ownerEmpty = listOf(both[0].copy(earned = emptyList(), pointsGained = 0), both[1])
        assertTrue(workoutAwardsSections(ownerEmpty, owner.id, users, "LB").isEmpty())
        assertTrue(workoutAwardsSections(emptyList(), owner.id, users, "LB").isEmpty())
        assertTrue(workoutAwardsSections(both, "u-someone-else", users, "LB").isEmpty())
    }

    @Test
    fun `the workout in progress shows no awards`() {
        assertFalse(showsWorkoutAwards(sessionId, activeSessionId = sessionId))
        assertTrue(showsWorkoutAwards(sessionId, activeSessionId = "s-other"))
        assertTrue(showsWorkoutAwards(sessionId, activeSessionId = null))
    }

    @Test
    fun `a workout that became the active one during the read shows nothing`() = runTest {
        var active: String? = null
        val shown = awardsCardContent(AwardsSummaryCard.LOAD_TIMEOUT_MS,
            read = { active = sessionId; both },
            stillWanted = { showsWorkoutAwards(sessionId, active) }) { workoutAwardsSections(it, owner.id, users, "LB") }
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `TalkBack reads the card as one sentence per line, without the separator dot`() {
        val s = workoutAwardsSections(both, owner.id, users, "LB").single()
        assertEquals(
            "Awards earned. ${s.awards[0].spoken}. ${s.awards[1].spoken}. " +
                "+${heavyHitter.points + 10} points, Score 1,250 after this workout. 3-week streak.",
            workoutAwardsSpoken(s)
        )
    }

    @Test
    fun `TalkBack hears separators as pauses`() {
        assertEquals("+1 point, Score 1 after this workout", spokenText("+1 point · Score 1 after this workout"))
        assertEquals("no separator", spokenText("no separator"))
    }

    @Test
    fun `TalkBack leaves out a missing streak`() {
        val noStreak = listOf(both[1].copy(streak = HistoryCalendar.Streak(0, 1)))
        val s = workoutAwardsSections(noStreak, partner.id, users, "LB").single()
        assertNull(s.streak)
        assertEquals("Awards earned. ${s.awards.single().spoken}. +50 points, Score 400 after this workout.", workoutAwardsSpoken(s))
    }

    /** Runs [body] with a scope for the reads (a supervisor scope, as the page's), cancelled at the end. */
    private suspend fun withReadScope(body: suspend (CoroutineScope) -> Unit) {
        val readScope = CoroutineScope(SupervisorJob())
        try {
            body(readScope)
        } finally {
            readScope.cancel()
        }
    }

    private fun CoroutineScope.reads(): List<Job> = coroutineContext[Job]!!.children.toList()

    @Test
    fun `a read past the limit hides the card at the limit, and its late result changes nothing`() = runTest {
        withReadScope { readScope ->
            val readStarted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val readDone = CompletableDeferred<Unit>()
            val builtFrom = mutableListOf<List<LifterAwards>>()
            // The query ends 1 ms (virtual) after the limit: a wait that lasted until the read ends would see it.
            launch {
                delay(AwardsSummaryCard.LOAD_TIMEOUT_MS + 1)
                release.countDown()
            }
            try {
                val waiting = async {
                    // A blocking query: cancelling it can't cut it short.
                    workoutAwardsSection(readScope, AwardsSummaryCard.LOAD_TIMEOUT_MS, read = {
                        readStarted.countDown()
                        try {
                            release.await()
                            both
                        } finally {
                            readDone.complete(Unit)
                        }
                    }, stillWanted = { true }) { lifters ->
                        builtFrom += lifters
                        workoutAwardsSections(lifters, owner.id, users, "LB")
                    }
                }
                runCurrent()
                // Blocks this thread, so no virtual time passes before the query is under way.
                readStarted.await()
                val section = waiting.await()
                assertNull(section, "the card is hidden: a kept card goes too")
                assertEquals(listOf(emptyList<LifterAwards>()), builtFrom, "built from nothing, as a timed-out read gives")
                assertEquals(AwardsSummaryCard.LOAD_TIMEOUT_MS, currentTime, "at the limit, without waiting for the read")
                assertFalse(readDone.isCompleted, "the read was still blocked when the card was hidden")
                assertTrue(readScope.reads().single().isCancelled, "the read is cancelled, not waited for")
            } finally {
                release.countDown()
            }
            readDone.await()
            readScope.reads().joinAll()
            assertEquals(listOf(emptyList<LifterAwards>()), builtFrom, "the late result is never used")
        }
    }

    @Test
    fun `a read within the limit shows the lifter's section and leaves no read behind`() = runTest {
        withReadScope { readScope ->
            val section = workoutAwardsSection(readScope, AwardsSummaryCard.LOAD_TIMEOUT_MS, read = { both }, stillWanted = { true },
                readDispatcher = StandardTestDispatcher(testScheduler)) { workoutAwardsSections(it, partner.id, users, "LB") }
            assertEquals(listOf(AwardText.title(workIn, "KG")), section!!.awards.map { a -> a.title })
            readScope.reads().joinAll()
            assertTrue(readScope.reads().isEmpty())
        }
    }

    @Test
    fun `a read that fails, finds nothing or ends unwanted hides the card`() = runTest {
        withReadScope { readScope ->
            val reads = StandardTestDispatcher(testScheduler)
            fun build(l: List<LifterAwards>) = workoutAwardsSections(l, owner.id, users, "LB")
            assertNull(workoutAwardsSection(readScope, AwardsSummaryCard.LOAD_TIMEOUT_MS,
                read = { throw IllegalStateException("db closed") }, stillWanted = { true }, readDispatcher = reads, build = ::build))
            assertNull(workoutAwardsSection(readScope, AwardsSummaryCard.LOAD_TIMEOUT_MS,
                read = { emptyList() }, stillWanted = { true }, readDispatcher = reads, build = ::build))
            var built = 0
            assertNull(workoutAwardsSection(readScope, AwardsSummaryCard.LOAD_TIMEOUT_MS,
                read = { both }, stillWanted = { false }, readDispatcher = reads) { built++; build(it) })
            assertEquals(0, built, "nothing is built once the card is no longer wanted")
            assertEquals(0L, currentTime, "each read ended within the limit")
        }
    }

    @Test
    fun `a waiter cancelled during the read, as when its page goes, cancels the read`() = runTest {
        withReadScope { readScope ->
            val readStarted = CountDownLatch(1)
            val waiting = async {
                workoutAwardsSection(readScope, AwardsSummaryCard.LOAD_TIMEOUT_MS, read = {
                    readStarted.countDown()
                    runInterruptible { CountDownLatch(1).await() }
                    both
                }, stillWanted = { true }) { workoutAwardsSections(it, owner.id, users, "LB") }
            }
            runCurrent()
            // Blocks this thread, so no virtual time passes before the read is under way.
            readStarted.await()
            val read = readScope.reads().single()
            waiting.cancel()
            waiting.join()
            assertTrue(read.isCancelled, "the read is cancelled with its waiter")
            read.join()
        }
    }
}
