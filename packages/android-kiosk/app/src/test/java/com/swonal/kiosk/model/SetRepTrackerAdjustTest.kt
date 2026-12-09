package com.swonal.kiosk.model

import com.swonal.kiosk.model.SetRepsPolicy.Decision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The +1 / −1 buttons on COMPLETED REPS ([SetRepTracker.adjust]): the shown and logged count is the
 * board's held count plus the lifter's correction, never below 0, and the correction ends with the
 * count it corrects.
 */
class SetRepTrackerAdjustTest {

    /** Weight on, the board counts 1..[reps], weight off (the V1 board zeroes its counter in that frame). */
    private fun SetRepTracker.lift(reps: Int, key: String = KEY) {
        onFrame(0, key)
        (1..reps).forEach { onFrame(it, key) }
        onFrame(0, key)
    }

    @Test
    fun `plus one adds a rep the board missed, minus one takes one back`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        tracker.onFrame(3, KEY)
        assertTrue(tracker.adjust(+1))
        assertEquals(4, tracker.setReps)
        assertEquals(3, tracker.countedReps)
        assertEquals(1, tracker.adjustment)
        // The board keeps counting: the correction stays on top of it.
        assertEquals(5, tracker.onFrame(4, KEY))
        assertTrue(tracker.adjust(-1))
        assertTrue(tracker.adjust(-1))
        assertEquals(3, tracker.setReps)
        assertEquals(-1, tracker.adjustment)
        assertEquals(4, tracker.countedReps)
    }

    @Test
    fun `the count never goes below 0`() {
        val tracker = SetRepTracker()
        assertFalse(tracker.adjust(-1), "nothing to take back")
        assertEquals(0, tracker.setReps)
        assertEquals(0, tracker.adjustment)

        tracker.lift(2)
        assertTrue(tracker.adjust(-1))
        assertTrue(tracker.adjust(-1))
        assertFalse(tracker.adjust(-1), "already at 0")
        assertEquals(0, tracker.setReps)
        assertEquals(-2, tracker.adjustment)
        // At 0 the log asks "No reps counted", as for a set the board counted nothing in.
        assertEquals(Decision.Confirm(10), SetRepsPolicy.decide(null, tracker.setReps, 10))
        // And +1 brings it back.
        assertTrue(tracker.adjust(+1))
        assertEquals(1, tracker.setReps)
    }

    @Test
    fun `the count never goes above the most a set can log`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        tracker.onFrame(SetRepsPolicy.MAX_REPS, KEY)
        assertFalse(tracker.adjust(+1))
        assertEquals(SetRepsPolicy.MAX_REPS, tracker.setReps)
        assertFalse(tracker.adjust(0))
    }

    @Test
    fun `a +1 with nothing counted yet counts, and the board's reps add to it`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY) // weight on, the board missed the first rep
        assertTrue(tracker.adjust(+1))
        assertEquals(1, tracker.setReps)
        assertEquals(3, tracker.onFrame(2, KEY))
        assertEquals(3, tracker.onFrame(0, KEY)) // weight off: held
    }

    @Test
    fun `the correction is kept when the board zeroes its counter at weight off`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        tracker.onFrame(10, KEY)
        tracker.adjust(+1)
        assertEquals(11, tracker.onFrame(0, KEY)) // weight off: the board reads 0, the set holds 10 + 1
        // A tap after the weight is off corrects the held count too.
        assertTrue(tracker.adjust(+1))
        assertEquals(12, tracker.setReps)
        // A weight-on with no rep (a false start) leaves both alone.
        assertEquals(12, tracker.onFrame(0, KEY))
        assertEquals(12, tracker.onFrame(0, KEY))
    }

    @Test
    fun `a later engagement that counts reps replaces the held count and its correction`() {
        val tracker = SetRepTracker()
        tracker.lift(8)
        tracker.adjust(+2)
        assertEquals(10, tracker.setReps)
        // Re-grip without logging: as before, the latest engagement wins, and the +2 was for the first one.
        tracker.onFrame(0, KEY)
        assertEquals(10, tracker.setReps, "nothing counted in the new engagement yet")
        assertEquals(1, tracker.onFrame(1, KEY))
        assertEquals(0, tracker.adjustment)
        assertEquals(2, tracker.onFrame(2, KEY))
    }

    @Test
    fun `a correction made in an engagement survives that engagement's own later reps`() {
        val tracker = SetRepTracker()
        tracker.lift(4)
        tracker.onFrame(0, KEY) // weight on again
        tracker.onFrame(1, KEY) // replaces the held 4
        assertTrue(tracker.adjust(+1))
        assertEquals(3, tracker.onFrame(2, KEY))
        assertEquals(4, tracker.onFrame(3, KEY))
        assertEquals(4, tracker.onFrame(0, KEY))
        assertEquals(1, tracker.adjustment)
    }

    @Test
    fun `logging or resetting the set clears the correction`() {
        val tracker = SetRepTracker()
        tracker.lift(5)
        tracker.adjust(+2)
        val gen = tracker.generation
        tracker.reset()
        assertEquals(0, tracker.setReps)
        assertEquals(0, tracker.adjustment)
        assertEquals(0, tracker.countedReps)
        assertEquals(gen + 1, tracker.generation)
        // The next set starts clean.
        tracker.lift(3)
        assertEquals(3, tracker.setReps)
    }

    @Test
    fun `logged with the weight still on - a tap after the log is for the next set`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        tracker.onFrame(6, KEY)
        tracker.adjust(+1)
        tracker.reset() // logged mid-lift: the board still shows 6
        assertEquals(0, tracker.onFrame(6, KEY))
        assertTrue(tracker.adjust(+1))
        assertEquals(1, tracker.setReps)
        assertEquals(2, tracker.onFrame(7, KEY)) // the board's next rep adds to it, not the old 6
    }

    @Test
    fun `a user, step or exercise change clears the correction`() {
        val tracker = SetRepTracker()
        tracker.lift(5)
        tracker.adjust(+1)
        val gen = tracker.generation
        assertEquals(0, tracker.onSetKey("session-1:1:ex-bench"))
        assertEquals(0, tracker.adjustment)
        assertEquals(gen + 1, tracker.generation)

        tracker.lift(5, "session-1:1:ex-bench")
        tracker.adjust(-2)
        assertEquals(0, tracker.onFrame(0, "other-user:1:ex-bench"))
        assertEquals(0, tracker.adjustment)
    }

    @Test
    fun `a tap keeps the set's generation, so a log queued for it still runs`() {
        val tracker = SetRepTracker()
        tracker.lift(5)
        val gen = tracker.generation
        tracker.adjust(+1)
        tracker.adjust(-1)
        assertEquals(gen, tracker.generation)
    }

    @Test
    fun `auto-log at weight off uses the corrected count`() {
        // Kevin's calf raise: target 12, the board counts 10 of the 12 reps lifted.
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        (1..10).forEach { tracker.onFrame(it, KEY) }
        // Without a correction the weight-off auto-log would not run (10 < 12).
        assertNull(SetRepTracker.autoLogReps(tracker.countedReps, targetReps = 12))
        // Two taps mid-set: the weight-off frame auto-logs 12, as if the board had counted them.
        tracker.adjust(+1)
        tracker.adjust(+1)
        val atWeightOff = tracker.onFrame(0, KEY)
        assertEquals(12, SetRepTracker.autoLogReps(atWeightOff, targetReps = 12))
        // A −1 below the target means no auto-log: the lifter logs by hand.
        tracker.adjust(-1)
        assertNull(SetRepTracker.autoLogReps(tracker.setReps, targetReps = 12))
    }

    @Test
    fun `the board's own count is never changed by a tap`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        tracker.onFrame(4, KEY)
        repeat(3) { tracker.adjust(+1) }
        assertEquals(4, tracker.countedReps)
        repeat(5) { tracker.adjust(-1) }
        assertEquals(4, tracker.countedReps)
        assertEquals(2, tracker.setReps)
    }

    @Test
    fun `a board restart below a correction keeps the sum at 0, so the next tap moves the count shown`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        tracker.onFrame(5, KEY)
        repeat(5) { assertTrue(tracker.adjust(-1)) }
        assertEquals(0, tracker.setReps)
        // Same engagement, no 0 frame between: the board's count drops to 2 (it restarted its count
        // between two frames, a daemon restart say), so the held count goes down under the −5.
        tracker.onFrame(2, KEY)
        assertEquals(2, tracker.countedReps)
        assertEquals(0, tracker.setReps)
        assertEquals(-2, tracker.adjustment, "the correction is what the count shown has, not -5")
        // A +1 now shows 1, not a hidden step from -3 to -2.
        assertTrue(tracker.adjust(+1))
        assertEquals(1, tracker.setReps)
        assertEquals(-1, tracker.adjustment)
        assertEquals(tracker.setReps, tracker.countedReps + tracker.adjustment)
    }

    @Test
    fun `a correction made by hand alone is replaced by a later engagement's first rep`() {
        val tracker = SetRepTracker()
        // Weight on, the board counts nothing, the lifter adds 3 by hand, weight off: 3 held.
        tracker.onFrame(0, KEY, weightOn = true)
        repeat(3) { assertTrue(tracker.adjust(+1)) }
        assertEquals(3, tracker.onFrame(0, KEY, weightOn = false))
        // Re-grip without logging: the latest engagement wins, as for a count the board made.
        assertEquals(3, tracker.onFrame(0, KEY, weightOn = true), "nothing counted in the new engagement yet")
        assertEquals(1, tracker.onFrame(1, KEY, weightOn = true))
        assertEquals(0, tracker.adjustment)
        // A correction in the new engagement is its own and survives its later reps.
        assertTrue(tracker.adjust(+1))
        assertEquals(3, tracker.onFrame(2, KEY, weightOn = true))
        assertEquals(3, tracker.onFrame(0, KEY, weightOn = false))
    }

    @Test
    fun `a tap on a held count after a re-grip edits that count and goes with it at the first new rep`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY, weightOn = true)
        (1..8).forEach { tracker.onFrame(it, KEY, weightOn = true) }
        assertTrue(tracker.adjust(+1))
        assertEquals(9, tracker.onFrame(0, KEY, weightOn = false))
        // Re-grip: the screen still shows the held 9, and a +1 now makes it 10.
        assertEquals(9, tracker.onFrame(0, KEY, weightOn = true))
        assertTrue(tracker.adjust(+1))
        assertEquals(10, tracker.setReps)
        // The new engagement's first rep replaces the held count and every tap made on it.
        assertEquals(1, tracker.onFrame(1, KEY, weightOn = true))
        assertEquals(0, tracker.adjustment)
    }

    @Test
    fun `a +1 before the board's first rep of the same engagement is kept, with the weight state given`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY, weightOn = false) // between sets
        tracker.onFrame(0, KEY, weightOn = true)
        assertTrue(tracker.adjust(+1))
        assertEquals(2, tracker.onFrame(1, KEY, weightOn = true))
        assertEquals(1, tracker.adjustment)
    }

    @Test
    fun `the board counting on past a +1 at the most a set can log keeps the count there`() {
        val tracker = SetRepTracker()
        tracker.onFrame(0, KEY)
        tracker.onFrame(SetRepsPolicy.MAX_REPS - 1, KEY)
        assertTrue(tracker.adjust(+1))
        assertEquals(SetRepsPolicy.MAX_REPS, tracker.setReps)
        assertEquals(SetRepsPolicy.MAX_REPS, tracker.onFrame(SetRepsPolicy.MAX_REPS, KEY))
        assertEquals(0, tracker.adjustment)
        assertFalse(tracker.adjust(+1))
        // A −1 still works from there.
        assertTrue(tracker.adjust(-1))
        assertEquals(SetRepsPolicy.MAX_REPS - 1, tracker.setReps)
    }

    @Test
    fun `a set counted only by hand and taken back to 0 stays held until it ends`() {
        val tracker = SetRepTracker()
        assertFalse(tracker.isHeld, "between sets")
        tracker.onFrame(0, KEY, weightOn = true)
        tracker.adjust(+1)
        tracker.adjust(+1)
        tracker.onFrame(0, KEY, weightOn = false)
        tracker.adjust(-1)
        tracker.adjust(-1)
        assertEquals(0, tracker.setReps)
        assertEquals(0, tracker.adjustment)
        assertTrue(tracker.isHeld, "+1 can bring a rep back")
        tracker.reset()
        assertFalse(tracker.isHeld)
        // A later engagement's first rep replaces it, as it does a correction.
        tracker.onFrame(0, KEY, weightOn = true)
        tracker.adjust(+1)
        tracker.adjust(-1)
        tracker.onFrame(0, KEY, weightOn = false)
        tracker.onFrame(0, KEY, weightOn = true)
        tracker.onFrame(1, KEY, weightOn = true)
        tracker.onFrame(0, KEY, weightOn = false)
        assertTrue(tracker.isHeld) // the new rep
        tracker.adjust(-1)
        assertEquals(0, tracker.setReps)
        assertTrue(tracker.isHeld)
    }

    @Test
    fun `a count held from an earlier engagement is told apart until the board counts again`() {
        val tracker = SetRepTracker()
        // Counted only by hand in this engagement: its own, not held from an earlier one.
        tracker.onFrame(0, KEY, weightOn = true)
        tracker.adjust(+1)
        assertFalse(tracker.heldFromEarlierEngagement)
        // The weight goes off with it held: the re-grip that follows counts nothing yet.
        tracker.onFrame(0, KEY, weightOn = false)
        tracker.onFrame(0, KEY, weightOn = true)
        assertTrue(tracker.heldFromEarlierEngagement)
        tracker.adjust(+1)
        assertTrue(tracker.heldFromEarlierEngagement, "a tap on the held count doesn't make it this engagement's")
        // The board's first rep replaces it: the count is this engagement's.
        tracker.onFrame(1, KEY, weightOn = true)
        assertFalse(tracker.heldFromEarlierEngagement)
        // Weight off with nothing held, or the set ended: nothing held from earlier.
        tracker.onFrame(0, KEY, weightOn = false)
        tracker.reset()
        assertFalse(tracker.heldFromEarlierEngagement)
        tracker.onFrame(0, KEY, weightOn = false)
        tracker.onFrame(0, KEY, weightOn = true)
        assertFalse(tracker.heldFromEarlierEngagement)
    }

    private companion object {
        const val KEY = "session-1:0:ex-bench"
    }
}
