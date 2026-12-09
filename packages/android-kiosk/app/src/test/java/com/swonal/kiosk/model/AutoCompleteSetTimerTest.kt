package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class AutoCompleteSetTimerTest {

    private val frameMs = 33L
    private val bottom = 60.0
    private val top = 120.0

    /** Drives an [AutoCompleteSetTimer] with simulated 30Hz telemetry. */
    private inner class Sim(
        var durationSec: Int = 10,
        var setKey: String = "user|ex",
        var context: String = "session|step0|50lb"
    ) {
        val timer = AutoCompleteSetTimer()
        var now = 1_000_000L
        var reps = 0
        var weightOn = true
        var left = bottom
        var right = bottom
        var fired = 0
        /** Reps added by hand on top of [reps] (the lifter's +1 / −1); passed as `heldReps`. */
        var handReps = 0
        /** The caller's set ([SetRepTracker.generation]). */
        var setGeneration = 0L

        fun frame(leftVel: Double = 0.0, rightVel: Double = 0.0): Boolean {
            val f = TelemetryFrame(
                weightEnabled = weightOn,
                repCount = reps,
                leftCable = CableData(position = left, velocity = leftVel),
                rightCable = CableData(position = right, velocity = rightVel)
            )
            val result = timer.onFrame(
                now, f, setKey, context, durationSec,
                repCount = reps, heldReps = reps + handReps, setGeneration = setGeneration
            )
            if (result) fired++
            now += frameMs
            return result
        }

        /** Stay put (both cables) for [ms]. */
        fun hold(ms: Long) {
            val end = now + ms
            while (now < end) frame()
        }

        /** One full rep (bottom → top → bottom, ~2.8 s); the rep is counted at the bottom. */
        fun rep(useLeft: Boolean = true, useRight: Boolean = true) {
            val steps = (2_800L / frameMs).toInt()
            for (i in 1..steps) {
                val phase = 2.0 * PI * i / steps
                val ext = (1.0 - cos(phase)) / 2.0
                val pos = bottom + ext * (top - bottom)
                val vel = sin(phase) * 40.0
                if (useLeft) left = pos
                if (useRight) right = pos
                frame(if (useLeft) vel else 0.0, if (useRight) vel else 0.0)
            }
            left = if (useLeft) bottom else left
            right = if (useRight) bottom else right
            reps++
            frame()
        }

        /** Move both cables linearly to [to] over [ms]. */
        fun moveTo(to: Double, ms: Long) {
            val steps = (ms / frameMs).toInt().coerceAtLeast(1)
            val from = left
            val vel = (to - from) / (ms / 1000.0)
            for (i in 1..steps) {
                left = from + (to - from) * i / steps
                right = left
                frame(vel, vel)
            }
        }

        /** Concentric to the top, where firmware counts the rep; stays at the top. */
        fun repCountedAtTop() {
            moveTo(top, 1_400)
            reps++
            frame()
        }
    }

    @Test
    fun `seconds setting is Off by default and clamps exact values`() {
        assertEquals(0, AutoCompleteSetTimer.normalizeSeconds(0))
        assertEquals(0, AutoCompleteSetTimer.normalizeSeconds(-4))
        assertEquals(3, AutoCompleteSetTimer.normalizeSeconds(1))
        assertEquals(7, AutoCompleteSetTimer.normalizeSeconds(7))
        assertEquals(60, AutoCompleteSetTimer.normalizeSeconds(600))
        assertEquals("Off", AutoCompleteSetTimer.label(0))
        assertEquals("7 sec", AutoCompleteSetTimer.label(7))
        assertEquals(listOf(0, 5, 10, 20), AutoCompleteSetTimer.QUICK_CHOICES_SECONDS)
    }

    @Test
    fun `Off never starts a countdown`() {
        val sim = Sim(durationSec = 0)
        sim.rep()
        sim.weightOn = false
        sim.hold(30_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `nothing happens before the first rep`() {
        val sim = Sim()
        sim.hold(15_000)
        sim.weightOn = false
        sim.hold(15_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `a set counted only by hand starts the countdown when the weight turns off, never before`() {
        val sim = Sim(durationSec = 5)
        // Weight on, the board counts nothing, the lifter taps +1 three times: nothing under load.
        sim.hold(500)
        sim.handReps = 3
        sim.hold(3_000)
        assertNull(sim.timer.countdown)
        // Weight off: armed as a counted set would be, and fires once.
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
        sim.hold(5_200)
        assertEquals(1, sim.fired)
        sim.hold(3_000)
        assertEquals(1, sim.fired)

        // Logged (the caller's set ends, count 0); the next set is again counted only by hand: the
        // fire before doesn't hold it off.
        sim.setGeneration++
        sim.handReps = 0
        sim.frame()
        assertNull(sim.timer.countdown)
        sim.weightOn = true
        sim.hold(500)
        sim.handReps = 2
        sim.hold(500)
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
        sim.hold(5_200)
        assertEquals(2, sim.fired)
    }

    @Test
    fun `a workout start before the first frame doesn't hold off a set counted only by hand`() {
        val sim = Sim(durationSec = 5)
        // The routine start cancels the countdown before any telemetry reached the timer.
        sim.timer.cancel()
        sim.hold(500) // weight on, the board counts nothing
        sim.handReps = 2
        sim.hold(500)
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
        sim.hold(5_200)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `reps already on the counter at the first frame still don't arm it after an early cancel`() {
        val sim = Sim(durationSec = 5)
        sim.timer.cancel()
        sim.reps = 4 // counted before this timer saw a frame (an app restart mid-set)
        sim.hold(500)
        sim.weightOn = false
        sim.hold(6_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `reps on the counter at the first frame plus a +1 don't make a set counted only by hand`() {
        for (earlyCancel in listOf(false, true)) {
            val sim = Sim(durationSec = 5)
            if (earlyCancel) sim.timer.cancel()
            sim.reps = 4 // counted before this timer saw a frame (an app restart mid-set): its baseline
            sim.hold(500)
            sim.handReps = 1
            sim.hold(300)
            sim.weightOn = false
            sim.hold(6_000)
            assertNull(sim.timer.countdown, "earlyCancel=$earlyCancel")
            assertEquals(0, sim.fired, "earlyCancel=$earlyCancel")
        }
    }

    @Test
    fun `a counted set taken back to 0 runs no countdown, a +1 back restarts it, and a cancel still holds it off`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.rep()
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
        // −2: nothing to log, so no countdown (and no fire that logs nothing and then holds it off).
        sim.handReps = -2
        sim.frame()
        assertNull(sim.timer.countdown)
        sim.hold(6_000)
        assertEquals(0, sim.fired)
        // +1 back on the same set: it runs again and fires.
        sim.handReps = -1
        sim.frame()
        assertNotNull(sim.timer.countdown)
        sim.hold(5_200)
        assertEquals(1, sim.fired)

        // A ✕ on a set taken to 0 and back still holds it off.
        val other = Sim(durationSec = 5)
        other.rep()
        other.weightOn = false
        other.frame()
        other.timer.cancel()
        other.handReps = -1
        other.frame()
        other.handReps = 0
        other.hold(6_000)
        assertNull(other.timer.countdown)
        assertEquals(0, other.fired)
    }

    @Test
    fun `rearmUnlessCancelledSince re-arms after the caller's own cancel, but not after a later one`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.weightOn = false
        sim.timer.cancel()
        sim.timer.rearmUnlessCancelledSince(sim.timer.cancels)
        sim.frame()
        assertNotNull(sim.timer.countdown, "no cancel since its own: re-armed")

        val other = Sim(durationSec = 5)
        other.rep()
        other.weightOn = false
        other.timer.cancel()
        val own = other.timer.cancels
        other.timer.cancel() // a ✕ after it
        other.timer.rearmUnlessCancelledSince(own)
        other.hold(6_000)
        assertNull(other.timer.countdown)
        assertEquals(0, other.fired)
    }

    @Test
    fun `a tap with the weight off and no weight-off edge for it starts nothing`() {
        val sim = Sim(durationSec = 5)
        sim.weightOn = false
        sim.hold(500)
        sim.handReps = 1
        sim.hold(6_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `a hand-counted countdown stops at 0, comes back with a tap, and a cancel holds it off`() {
        val sim = Sim(durationSec = 5)
        sim.hold(300)
        sim.handReps = 2
        sim.hold(300)
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
        // Taken back to 0: nothing to log, the countdown stops.
        sim.handReps = 0
        sim.frame()
        assertNull(sim.timer.countdown)
        // +1 again on the same set: it runs again.
        sim.handReps = 1
        sim.frame()
        assertNotNull(sim.timer.countdown)
        // ✕: held off, also across taps, until the set ends.
        sim.timer.cancel()
        sim.handReps = 2
        sim.hold(6_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
        // A re-grip that the board counts nothing in doesn't clear the ✕ either, as for a counted set.
        sim.weightOn = true
        sim.hold(300)
        sim.weightOn = false
        sim.hold(6_000)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `turning the weight off after a rep starts the countdown immediately and fires once`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.weightOn = false
        sim.left = 0.0
        sim.right = 0.0
        sim.frame()
        val cd = sim.timer.countdown
        assertNotNull(cd)
        assertEquals(5, cd!!.secondsRemaining(sim.now))
        sim.hold(4_800)
        assertEquals(0, sim.fired)
        sim.hold(400)
        assertEquals(1, sim.fired)
        sim.hold(20_000)
        assertEquals(1, sim.fired, "must not fire again until the next set")
    }

    @Test
    fun `weight on - idle at the bottom starts after the settle window and fires`() {
        val sim = Sim(durationSec = 10)
        sim.rep()
        sim.rep()
        sim.hold(AutoCompleteSetTimer.SETTLE_MS - 200)
        assertNull(sim.timer.countdown, "still inside the settle window")
        sim.hold(400)
        assertNotNull(sim.timer.countdown)
        sim.hold(9_500)
        assertEquals(0, sim.fired)
        sim.hold(600)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `a slow grind or hold mid-rep never starts the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        // Pull halfway up and stall there (sticking point / isometric hold).
        sim.left = 95.0
        sim.right = 95.0
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `holding at the top right after rep 1 does not count as rest`() {
        val sim = Sim(durationSec = 5)
        // Concentric up to the top; this time the rep is counted at the top.
        val steps = 40
        for (i in 1..steps) {
            sim.left = bottom + (top - bottom) * i / steps
            sim.right = sim.left
            sim.frame(30.0, 30.0)
        }
        sim.reps = 1
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `a new rep during the countdown restarts it`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(2_000)
        val first = sim.timer.countdown
        assertNotNull(first)
        sim.rep()
        assertNull(sim.timer.countdown, "a new rep clears the countdown")
        sim.hold(1_500)
        val second = sim.timer.countdown
        assertNotNull(second)
        assertTrue(second!!.startedAtMs > first!!.startedAtMs)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `moving out of the rest zone cancels the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(2_000)
        assertNotNull(sim.timer.countdown)
        sim.left = bottom + 20.0
        sim.right = bottom + 20.0
        sim.frame(25.0, 25.0)
        assertNull(sim.timer.countdown)
        sim.hold(10_000)
        assertEquals(0, sim.fired, "still out of the rest zone")
    }

    @Test
    fun `letting the handles retract during the countdown does not cancel it`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
        // Walk the handles back to the arm: cables retract well below the rep bottom.
        for (i in 1..30) {
            sim.left = bottom - i * 2.0
            sim.right = bottom - i * 2.0
            sim.frame(-20.0, -20.0)
        }
        assertNotNull(sim.timer.countdown)
        sim.hold(5_000)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `pulling out again after retracting cancels the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(1_500)
        sim.left = 30.0
        sim.right = 30.0
        sim.frame(-10.0, -10.0)
        assertNotNull(sim.timer.countdown)
        sim.left = 36.0
        sim.right = 36.0
        sim.frame(15.0, 15.0)
        assertNull(sim.timer.countdown)
    }

    @Test
    fun `small jitter at rest does not cancel the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(1_200)
        assertNotNull(sim.timer.countdown)
        val end = sim.now + 6_000
        var flip = false
        while (sim.now < end) {
            flip = !flip
            sim.left = bottom + if (flip) 1.5 else -1.0
            sim.right = bottom + if (flip) -1.0 else 1.5
            sim.frame(if (flip) 1.5 else -1.5, if (flip) -1.5 else 1.5)
        }
        assertEquals(1, sim.fired)
    }

    @Test
    fun `cancel stops the countdown until the next rep`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
        sim.timer.cancel()
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown, "re-armed by the next rep")
    }

    @Test
    fun `cancel with the weight off stays cancelled`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.weightOn = false
        sim.frame()
        sim.timer.cancel()
        sim.hold(20_000)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `a settings change (weight, mode, step) restarts the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
        sim.context = "session|step0|55lb"
        sim.frame()
        assertNull(sim.timer.countdown)
        // Reps still on the counter, so it re-arms from scratch for the new settings.
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
    }

    @Test
    fun `after a weight change mid-set a hold mid-rep still never starts the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        // Pull halfway up, then tap +5 lb while holding there: the set's cable range (and so
        // the rest-zone rule) must survive the weight change.
        sim.left = 95.0
        sim.right = 95.0
        sim.frame()
        sim.context = "session|step0|55lb"
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `weight on with no cable travel fails closed until the weight is turned off`() {
        val sim = Sim(durationSec = 5)
        sim.frame()
        // A rep is counted but neither cable moved far enough to locate the bottom of the rep.
        sim.reps = 1
        sim.left = 95.0
        sim.right = 95.0
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown, "weight off still starts it immediately")
    }

    @Test
    fun `a different lifter or exercise does not reuse reps already on the counter`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.rep()
        sim.setKey = "partner|ex"
        sim.frame()
        sim.weightOn = false
        sim.hold(20_000)
        assertNull(sim.timer.countdown, "those reps belong to the previous lifter")
        assertEquals(0, sim.fired)
        sim.weightOn = true
        sim.frame()
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown, "the new lifter's own rep arms it")
    }

    @Test
    fun `cancel survives a settings change and routine finish until the rep counter changes`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(1_500)
        sim.timer.cancel()
        // Finishing a routine: the step context changes and the weight goes off.
        sim.context = "none|free|50lb"
        sim.weightOn = false
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
        sim.reps = 0
        sim.frame()
        sim.weightOn = true
        sim.frame()
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
    }

    @Test
    fun `discardReps keeps reps from a finished workout from arming the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.reps = 4
        sim.rep()
        sim.timer.cancel()
        // A rep counted while the finish is turning the weight off clears the ✕ suppression...
        sim.rep()
        val before = sim.timer.generation
        // ...but the finished workout takes the reps on the counter with it.
        sim.timer.discardReps()
        assertNotEquals(before, sim.timer.generation)
        sim.weightOn = false
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `after discardReps a genuine new rep still arms and fires once`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.rep()
        sim.timer.discardReps()
        sim.hold(3_000)
        assertNull(sim.timer.countdown)
        sim.rep()
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
        sim.hold(6_000)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `after discardReps a rep counter reset does not arm the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.rep()
        sim.timer.discardReps()
        sim.reps = 0
        sim.weightOn = false
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `after discardReps a rearm still does not arm on the finished workout's reps`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.rep()
        sim.timer.discardReps()
        // A dropped fire re-arms the timer: the reps on the counter still belong to the finished workout.
        sim.timer.rearm()
        sim.weightOn = false
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `generation changes with the set and stays put while idle`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        val afterRep = sim.timer.generation
        sim.hold(3_000)
        assertEquals(afterRep, sim.timer.generation, "idle frames and the countdown itself don't change it")
        sim.timer.cancel()
        val afterCancel = sim.timer.generation
        assertNotEquals(afterRep, afterCancel)
        sim.context = "session|step0|55lb"
        sim.frame()
        assertNotEquals(afterCancel, sim.timer.generation)
        val afterContext = sim.timer.generation
        sim.reps = 0
        sim.frame()
        assertNotEquals(afterContext, sim.timer.generation)
    }

    @Test
    fun `handles retracting while the weight is off do not move the rest point`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.rep()
        sim.weightOn = false
        sim.frame()
        sim.timer.cancel()
        // Slack handles retract to the arm while the weight is off.
        sim.left = 10.0
        sim.right = 10.0
        sim.hold(3_000)
        // Re-grip, re-engage, finish the set and rest at the usual bottom.
        sim.left = bottom
        sim.right = bottom
        sim.weightOn = true
        sim.frame()
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
        sim.hold(5_000)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `a mid-set re-grip under load fails closed until the weight is turned off`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        // Walk the handles back toward the arm under load, then carry on.
        for (i in 1..20) {
            sim.left = bottom - i * 2.0
            sim.right = bottom - i * 2.0
            sim.frame(-20.0, -20.0)
        }
        sim.rep()
        sim.rep()
        sim.hold(10_000)
        assertNull(sim.timer.countdown, "the set's bottom is now the re-grip point: stricter, never looser")
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown, "turning the weight off still starts it")
    }

    @Test
    fun `partial reps after full reps never make a hold partway down count as rest`() {
        val sim = Sim(durationSec = 5)
        sim.repCountedAtTop()
        sim.moveTo(bottom, 1_400)
        sim.repCountedAtTop()
        sim.moveTo(bottom, 1_400)
        sim.repCountedAtTop()
        // Partials: lower only to 95 and back up, twice, then hold at 95.
        repeat(2) {
            sim.moveTo(95.0, 700)
            sim.repCountedAtTop()
        }
        sim.moveTo(95.0, 700)
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `a single rep started from the docked handles only completes once the weight is off`() {
        val sim = Sim(durationSec = 5)
        // Weight engaged with the handles at the arm, then walked out to the start position.
        sim.left = 10.0
        sim.right = 10.0
        sim.hold(1_000)
        sim.moveTo(bottom, 1_000)
        sim.rep()
        sim.hold(10_000)
        assertNull(sim.timer.countdown, "rep 1's bottom can't be told apart from the walk-in: fail closed")
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
    }

    @Test
    fun `with reps counted at the top a hold partway down never starts the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.repCountedAtTop()
        sim.moveTo(bottom, 1_400)
        sim.repCountedAtTop()
        // Lower partway (bottom 60, top 120) and hold still at 95.
        sim.moveTo(95.0, 1_000)
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `with reps counted at the top resting at the bottom starts the countdown`() {
        val sim = Sim(durationSec = 5)
        sim.repCountedAtTop()
        sim.moveTo(bottom, 1_400)
        sim.repCountedAtTop()
        sim.moveTo(bottom, 1_400)
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
        sim.hold(5_000)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `rearm after a dropped fire allows a fresh countdown without a new rep`() {
        val sim = Sim(durationSec = 3)
        sim.rep()
        sim.weightOn = false
        sim.hold(3_200)
        assertEquals(1, sim.fired)
        // The caller couldn't log it (e.g. the weight changed in the same instant): re-arm.
        sim.context = "session|step0|55lb"
        sim.timer.rearm()
        sim.frame()
        assertNotNull(sim.timer.countdown)
        sim.hold(3_200)
        assertEquals(2, sim.fired)
    }

    @Test
    fun `a single rep counted at the top from a mid-range start fails closed under load`() {
        val sim = Sim(durationSec = 5)
        // Weight engaged with the handles already partway out, rep 1 counted at the top.
        sim.left = 90.0
        sim.right = 90.0
        sim.frame()
        sim.repCountedAtTop()
        sim.moveTo(95.0, 700)
        sim.hold(20_000)
        assertNull(sim.timer.countdown, "rep 1's cycle has no proven bottom")
        assertEquals(0, sim.fired)
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown, "turning the weight off still starts it")
    }

    @Test
    fun `reps already on the counter at the first frame (app restart mid-set) are not counted`() {
        val sim = Sim(durationSec = 5)
        sim.reps = 4
        sim.left = 95.0
        sim.right = 95.0
        sim.frame()
        sim.weightOn = false
        sim.hold(20_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
        sim.weightOn = true
        sim.left = bottom
        sim.right = bottom
        sim.frame()
        sim.rep()
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown, "a rep after the restart arms it")
    }

    @Test
    fun `re-engaging the weight right after a weight-off fire invalidates it`() {
        val sim = Sim(durationSec = 3)
        sim.rep()
        sim.weightOn = false
        sim.hold(3_200)
        assertEquals(1, sim.fired)
        val atFire = sim.timer.generation
        // The weight-on frame arrives before the caller has logged the fire.
        sim.weightOn = true
        sim.frame()
        assertNotEquals(atFire, sim.timer.generation)
        // While the weight stays off, the fire stays valid.
        val sim2 = Sim(durationSec = 3)
        sim2.rep()
        sim2.weightOn = false
        sim2.hold(3_200)
        val atFire2 = sim2.timer.generation
        sim2.hold(500)
        assertEquals(atFire2, sim2.timer.generation)
    }

    @Test
    fun `changing the timer length mid-countdown restarts it with the new length`() {
        val sim = Sim(durationSec = 10)
        sim.rep()
        sim.weightOn = false
        sim.frame()
        sim.hold(2_000)
        sim.durationSec = 20
        sim.frame()
        val cd = sim.timer.countdown
        assertNotNull(cd)
        assertEquals(20, cd!!.secondsRemaining(sim.now))
        sim.hold(19_000)
        assertEquals(0, sim.fired, "the old 10 s countdown must not fire")
        sim.hold(1_500)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `nowMs is monotonic`() {
        val a = AutoCompleteSetTimer.nowMs()
        val b = AutoCompleteSetTimer.nowMs()
        assertTrue(b >= a)
    }

    @Test
    fun `after firing, the rep reset starts a fresh set that can fire again`() {
        val sim = Sim(durationSec = 3)
        sim.rep()
        sim.hold(5_000)
        assertEquals(1, sim.fired)
        sim.reps = 0 // daemon resets reps after the set is logged
        sim.hold(10_000)
        assertEquals(1, sim.fired)
        sim.rep()
        sim.hold(5_000)
        assertEquals(2, sim.fired)
    }

    @Test
    fun `re-engaging the weight after a release restarts with the settle window`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.weightOn = false
        sim.frame()
        assertNotNull(sim.timer.countdown)
        sim.hold(2_000)
        sim.weightOn = true
        sim.frame()
        assertNull(sim.timer.countdown)
        sim.hold(AutoCompleteSetTimer.SETTLE_MS + 200)
        assertNotNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `single-arm sets ignore the idle cable`() {
        val sim = Sim(durationSec = 5)
        sim.right = 140.0 // unused handle parked somewhere far out
        sim.rep(useLeft = true, useRight = false)
        sim.rep(useLeft = true, useRight = false)
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
        sim.hold(5_000)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `turning the setting Off mid-countdown clears it`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.hold(1_500)
        assertNotNull(sim.timer.countdown)
        sim.durationSec = 0
        sim.frame()
        assertNull(sim.timer.countdown)
        sim.hold(10_000)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `a telemetry gap longer than a second restarts the countdown instead of firing`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.weightOn = false
        sim.frame()
        val first = sim.timer.countdown
        assertNotNull(first)
        sim.hold(2_000)
        val before = sim.timer.generation
        // No frames for 4 s: the countdown's deadline passes during the gap.
        sim.now += 4_000
        val backAt = sim.now
        assertFalse(sim.frame(), "a deadline that passed during the gap must not fire")
        assertNotEquals(before, sim.timer.generation)
        val restarted = sim.timer.countdown
        assertNotNull(restarted)
        assertEquals(backAt, restarted!!.startedAtMs)
        sim.hold(4_800)
        assertEquals(0, sim.fired)
        sim.hold(400)
        assertEquals(1, sim.fired)
    }

    @Test
    fun `a telemetry gap under a second still fires at the deadline`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.weightOn = false
        sim.frame()
        val cd = sim.timer.countdown
        assertNotNull(cd)
        sim.hold(4_500)
        assertEquals(0, sim.fired)
        sim.now += 900 // ~933 ms since the previous frame, and past the deadline
        assertTrue(sim.now >= cd!!.endsAtMs)
        assertTrue(sim.frame())
        assertEquals(1, sim.fired)
    }

    @Test
    fun `a telemetry gap does not undo a cancel`() {
        val sim = Sim(durationSec = 5)
        sim.rep()
        sim.weightOn = false
        sim.frame()
        sim.timer.cancel()
        sim.now += 3_000
        sim.hold(10_000)
        assertNull(sim.timer.countdown)
        assertEquals(0, sim.fired)
    }

    @Test
    fun `a telemetry gap restarts the settle window with the weight on`() {
        val sim = Sim(durationSec = 10)
        sim.rep()
        sim.rep()
        sim.hold(AutoCompleteSetTimer.SETTLE_MS - 200)
        assertNull(sim.timer.countdown)
        sim.now += 2_000
        sim.frame()
        assertNull(sim.timer.countdown, "rest seen before the gap doesn't count")
        sim.hold(AutoCompleteSetTimer.SETTLE_MS - 200)
        assertNull(sim.timer.countdown)
        sim.hold(400)
        assertNotNull(sim.timer.countdown)
    }

    @Test
    fun `countdown helpers`() {
        val cd = AutoCompleteCountdown(startedAtMs = 1_000L, endsAtMs = 11_000L)
        assertEquals(10, cd.secondsRemaining(1_000L))
        assertEquals(10, cd.secondsRemaining(1_001L))
        assertEquals(1, cd.secondsRemaining(10_999L))
        assertEquals(0, cd.secondsRemaining(11_000L))
        assertEquals(0.5f, cd.elapsedFraction(6_000L))
        assertFalse(cd.elapsedFraction(50_000L) > 1f)
    }
}
