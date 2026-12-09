package com.swonal.kiosk.model

import kotlin.math.abs
import kotlin.math.ceil

/**
 * A running "Auto-Complete Set" countdown. Times come from [AutoCompleteSetTimer.nowMs], a
 * monotonic clock, so a wall-clock change (e.g. an NTP sync after boot) can't end it early.
 */
data class AutoCompleteCountdown(
    val startedAtMs: Long,
    val endsAtMs: Long
) {
    val totalMs: Long
        get() = (endsAtMs - startedAtMs).coerceAtLeast(1L)

    fun secondsRemaining(nowMs: Long): Int {
        val diff = endsAtMs - nowMs
        return if (diff > 0L) ceil(diff / 1000.0).toInt() else 0
    }

    /** 0.0 when the countdown just started, 1.0 when it has run out. */
    fun elapsedFraction(nowMs: Long): Float =
        ((nowMs - startedAtMs).toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
}

/**
 * Pure decision logic for the optional per-profile "Auto-Complete Set" timer.
 *
 * Feed it every telemetry frame via [onFrame]. When the countdown runs out, [onFrame]
 * returns `true` exactly once and the caller logs the set through the exact same path as
 * the "Complete & Log Set" button.
 *
 * When the countdown starts (only once at least 1 rep has been counted for this set, and only
 * while the count a log would store, `heldReps`, is above 0: a set the lifter took back to 0 with
 * −1 has nothing to log, so it waits until a +1 brings a rep back):
 * - **Weight turned off:** immediately. Also for a set whose reps were all added by hand (the
 *   lifter's +1 on a move the board didn't count at all for this set, `heldReps`): turning the
 *   weight off with such a count arms it as a counted rep would, so with the timer on that set
 *   still logs by itself. Only that weight-off edge arms it: a tap with the weight off and no such
 *   edge does not, and reps the board counted before this timer saw them (its baseline) never
 *   make a set "counted only by hand".
 * - **Weight on:** once every cable used in this set has been nearly still
 *   (< [STILL_VELOCITY] cm/s) *and* back in its rest zone (within [REST_ZONE_CM] of the set's
 *   bottom, and at least [BELOW_TOP_CM] below the set's highest point) for [SETTLE_MS].
 *   The set's bottom is the lowest weight-on position across its *complete* rep cycles after
 *   rep 1 (a cycle runs from one rep count to the next, so it holds a real bottom whether the
 *   firmware counts the rep at the top or at the bottom). Frames after the latest rep count
 *   never lower it, so a hold partway down never counts as rest. The cycle ending at rep 1 is
 *   left out once later cycles exist, because it may include walking the handles out from the
 *   arm; so if every rep after the first is a partial, the bottom of those partials is the
 *   bottom. With only one rep, that first cycle is used only if the rep was counted at its low
 *   point (bottom-counting firmware); otherwise it fails closed until rep 2. Weight-off frames
 *   are ignored, so slack handles retracting to the arm don't move it. The rest-zone rule keeps
 *   the timer from starting during a slow grind or an isometric hold away from the bottom,
 *   so finishing a routine (which turns the weight off) can never happen under load.
 *
 * With the weight on it fails closed: if neither cable traveled at least [USED_TRAVEL_CM] since
 * the set started, there is no evidence of where "rest" is, so no countdown starts until the
 * weight is turned off.
 *
 * What restarts it from the beginning:
 * - a new rep, the weight being turned back on, or any settings change (routine step, weight,
 *   mode) — the caller encodes those in `contextKey`. The set's cable ranges are kept, so the
 *   rest-zone rule still applies after e.g. a +5 lb tap;
 * - a different lifter or exercise (`setKey`): the cable ranges are forgotten and only reps
 *   counted after the change arm the timer, so one lifter's reps never complete another's set;
 * - with the weight on: a used cable leaving its rest zone or being pulled out more than
 *   [MOVE_RESET_CM] past where the countdown started (letting it retract is fine).
 *
 * [cancel] (the ✕ button) stops the current countdown and keeps it off until the rep counter
 * changes (a new rep, or the reset after a set is logged) or the caller's set ends
 * (`setGeneration`, which also ends a set counted only by hand). Settings changes do not re-arm it.
 * [discardReps] (the caller finishing the workout) also hands the reps already on the counter
 * to the finished workout, so only a rep beyond them (or a fresh count after a reset) arms it.
 *
 * A gap of more than [MAX_FRAME_GAP_MS] between frames (a telemetry outage or a reconnect,
 * including one that ends in a switch between telemetry sources) restarts the countdown and the
 * settle window, since what the cables did in between is unknown; a countdown that ran out during
 * such a gap never fires on the first frame back. A shorter gap (for example the repository's
 * switch to local frames after a ~0.5 s server stall) does not restart it: a countdown that ran
 * out meanwhile fires on the next frame, which still has to pass the usual checks (with the
 * weight on, the cables still at rest). [interrupt] does the same as a long gap for a caller that
 * knows telemetry stopped. Neither changes whether a ✕ is still holding it off.
 *
 * [generation] changes whenever the set the countdown belongs to may have changed, so a caller
 * that acts on [onFrame] returning `true` later (asynchronously) can check it is still current.
 *
 * Kept free of Android dependencies so it can be unit tested on the JVM. Not thread-safe:
 * the repository calls it under its telemetry lock.
 */
class AutoCompleteSetTimer {

    companion object {
        /** Exact-seconds range offered in Settings. `0` means Off (the default). */
        const val MIN_SECONDS: Int = 3
        const val MAX_SECONDS: Int = 60

        /** Quick choices shown in the Settings picker (Off, 5, 10, 20). */
        val QUICK_CHOICES_SECONDS: List<Int> = listOf(0, 5, 10, 20)

        /** Frames come at ~30 Hz; a longer gap than this restarts the countdown (see [onFrame]). */
        const val MAX_FRAME_GAP_MS: Long = 1_000L

        /** Cable speed (cm/s) below which a cable counts as still. */
        const val STILL_VELOCITY: Double = 2.0

        /** How far (cm) above the set's lowest cable position still counts as "at rest". */
        const val REST_ZONE_CM: Double = 10.0

        /** How long the cables must be still and at rest before the countdown starts (weight on). */
        const val SETTLE_MS: Long = 1_000L

        /** Pulling a cable out this far (cm) past the countdown's starting point cancels it (weight on). */
        const val MOVE_RESET_CM: Double = 4.0

        /** A cable that traveled at least this far (cm) during the set is "in use". */
        const val USED_TRAVEL_CM: Double = 15.0

        /** A used cable must also be at least this far (cm) below the set's highest point to be "at rest". */
        const val BELOW_TOP_CM: Double = 10.0

        /** Unknown, negative or out-of-range values: 0 stays Off, everything else is clamped. */
        fun normalizeSeconds(seconds: Int): Int = when {
            seconds <= 0 -> 0
            else -> seconds.coerceIn(MIN_SECONDS, MAX_SECONDS)
        }

        /** Monotonic milliseconds for [onFrame] and for rendering a [AutoCompleteCountdown]. */
        fun nowMs(): Long = System.nanoTime() / 1_000_000L

        fun label(seconds: Int): String {
            val s = normalizeSeconds(seconds)
            return if (s == 0) "Off" else "$s sec"
        }
    }

    private class CableTrack {
        var setMin = Double.NaN
        var setMax = Double.NaN
        /** Lowest weight-on position in the rep cycle in progress (since the last rep count, or the set start). */
        var cycleMin = Double.NaN
        /**
         * Lowest position of the cycle that ended with the set's first rep, kept only if that rep
         * was counted near it (otherwise the cycle may have started mid-range: NaN, fail closed).
         */
        var firstCycleMin = Double.NaN
        /** Lowest position across the complete cycles after the first rep (NaN until rep 2). */
        var repsBottom = Double.NaN
        var cyclesClosed = 0
        var anchor = Double.NaN

        /** The rest point (NaN = unknown, which fails closed). */
        val restMin: Double
            get() = if (!repsBottom.isNaN()) repsBottom else firstCycleMin

        fun reset() {
            setMin = Double.NaN
            setMax = Double.NaN
            cycleMin = Double.NaN
            firstCycleMin = Double.NaN
            repsBottom = Double.NaN
            cyclesClosed = 0
            anchor = Double.NaN
        }

        /** A rep was counted on this frame: close the cycle (it includes this frame) and start the next. */
        fun newRep(pos: Double, weightOn: Boolean) {
            if (cyclesClosed == 0) {
                val countedAtLow = weightOn && !cycleMin.isNaN() && pos <= cycleMin + REST_ZONE_CM
                firstCycleMin = if (countedAtLow) cycleMin else Double.NaN
            } else if (!cycleMin.isNaN()) {
                repsBottom = if (repsBottom.isNaN()) cycleMin else minOf(repsBottom, cycleMin)
            }
            cyclesClosed++
            cycleMin = if (weightOn) pos else Double.NaN
        }

        /** Call for weight-on frames only. */
        fun track(pos: Double) {
            setMin = if (setMin.isNaN()) pos else minOf(setMin, pos)
            setMax = if (setMax.isNaN()) pos else maxOf(setMax, pos)
            cycleMin = if (cycleMin.isNaN()) pos else minOf(cycleMin, pos)
        }

        val travel: Double
            get() = if (setMin.isNaN() || setMax.isNaN()) 0.0 else setMax - setMin

        /**
         * Near the set's bottom ([restMin]), and clearly below the highest point of the set (so a
         * hold at the top right after a rep never counts). Without a known bottom it fails closed.
         */
        fun inRestZone(pos: Double): Boolean {
            val nearBottom = !restMin.isNaN() && pos <= restMin + REST_ZONE_CM
            val belowTop = setMax.isNaN() || pos <= setMax - BELOW_TOP_CM
            return nearBottom && belowTop
        }
    }

    private val left = CableTrack()
    private val right = CableTrack()

    private var setKey: String? = null
    private var contextKey: String? = null
    private var lastRepCount: Int = 0
    /** Reps already on the counter when the lifter or exercise changed; only reps above it count. */
    private var repBaseline: Int = 0
    /** The caller's set ([onFrame]'s `setGeneration`) on the previous frame; null before the first. */
    private var lastSetGeneration: Long? = null
    /**
     * The weight last turned off with reps held only by hand (added by the lifter, none counted by
     * the board for this set): that set arms the weight-off countdown ([onFrame]'s `heldReps`)
     * until the weight goes back on or the set ends.
     */
    private var handCountedOff: Boolean = false
    private var prevWeightEnabled: Boolean = false
    private var settleSinceMs: Long? = null
    /** When the previous frame arrived ([Long.MIN_VALUE] before the first one). */
    private var lastFrameAtMs: Long = Long.MIN_VALUE

    /** Set after the countdown fired or was cancelled; cleared only when the rep counter changes. */
    private var suppressed: Boolean = false

    /**
     * Bumped on every new rep, rep reset, lifter/exercise/settings change, weight on/off, telemetry
     * gap, [cancel], [interrupt] and [discardReps].
     * Capture it when [onFrame] returns `true` and compare before acting on it later.
     */
    var generation: Long = 0L
        private set

    /** The running countdown, or `null` when none is showing. */
    var countdown: AutoCompleteCountdown? = null
        private set

    /**
     * Counts [cancel]s. A caller that cancelled and may take it back later ([rearmUnlessCancelledSince])
     * reads it right after its own [cancel].
     */
    var cancels: Long = 0L
        private set

    /** The ✕ button: stop this countdown. It re-arms when the rep counter next changes. */
    fun cancel() {
        stopCountdown()
        suppressed = true
        cancels++
        generation++
    }

    /**
     * The workout was finished: the reps on the counter belong to it, not to a next set. Stops the
     * countdown and keeps it off until a rep beyond them is counted or the counter is reset (which
     * starts a fresh set that only arms on its own first rep).
     */
    fun discardReps() {
        stopCountdown()
        repBaseline = lastRepCount
        suppressed = true
        generation++
    }

    /**
     * Telemetry stopped (e.g. the hardware disconnected): stop the countdown and the settle window,
     * so it restarts in full once frames are back. A ✕ still holds it off.
     */
    fun interrupt() {
        stopCountdown()
        generation++
    }

    /**
     * The caller dropped a fire it could no longer act on (the set changed before it could be
     * logged): allow a fresh countdown instead of staying quiet until the next rep.
     */
    fun rearm() {
        stopCountdown()
        suppressed = false
        generation++
    }

    /**
     * [rearm], unless a [cancel] came after the caller's own one (it read [cancels] right after it):
     * a log that found nothing to log gives back the hold-off it and its fire left, but never a
     * later ✕'s.
     */
    fun rearmUnlessCancelledSince(cancelsAtOwnCancel: Long) {
        if (cancels == cancelsAtOwnCancel) rearm()
    }

    /**
     * @param nowMs a monotonic clock reading.
     * @param setKey who is lifting what (lifter, exercise). A change starts a new set.
     * @param contextKey the set's settings (routine step, target weight, mode). A change
     *   restarts the countdown but keeps the set's reps and cable ranges.
     * @param durationSec the active lifter's setting; `0` (Off) disables the countdown.
     * @param repCount the set's rep count as the board counted it. The repository passes the board's
     *   held count ([SetRepTracker.countedReps], without the lifter's +1 / −1): the V1 board zeroes
     *   [TelemetryFrame.repCount] in the frame that turns the weight off, which would read as a
     *   reset and never start the weight-off countdown, and a tap is not a rep (it closes no cable
     *   cycle), so a +1 never re-arms the countdown and a −1 never reads as a reset.
     * @param heldReps the count a log of the set would store ([SetRepTracker.setReps], the board's
     *   count plus the lifter's correction). At 0 (a set taken back to 0 with −1) no countdown runs:
     *   it would log nothing; a +1 restarts it, and a ✕ still holds it off. Otherwise used only with
     *   the weight off, and only for a set the board counted nothing for (`repCount` 0, so reps
     *   counted before this timer saw them, its baseline, don't qualify): such a set turned off
     *   with reps added by hand starts the weight-off countdown as a counted one would; taking them
     *   back to 0 stops it, adding one again restarts it.
     * @param setGeneration the caller's set ([SetRepTracker.generation]): a change (a log, a reset,
     *   a lifter, step or exercise change) is a fresh set, as a drop of [repCount] is, so a set
     *   counted only by hand ends too (a ✕ or a fire no longer holds the next one off).
     * @return `true` exactly once, when the countdown runs out.
     */
    fun onFrame(
        nowMs: Long,
        frame: TelemetryFrame,
        setKey: String,
        contextKey: String,
        durationSec: Int,
        repCount: Int = frame.repCount,
        heldReps: Int = repCount,
        setGeneration: Long = 0L
    ): Boolean {
        val reps = repCount
        val duration = normalizeSeconds(durationSec)

        // 0. Frames stopped for over a second (an outage or reconnect, possibly ending in a source
        // switch): restart the countdown and the settle window instead of acting on a deadline or
        // a rest seen before the gap.
        val gap = lastFrameAtMs != Long.MIN_VALUE && nowMs - lastFrameAtMs > MAX_FRAME_GAP_MS
        lastFrameAtMs = nowMs
        if (gap) interrupt()

        // 1. The rep counter was reset, or the caller's set ended (a set was logged, or a new
        // exercise): a fresh set.
        val setEnded = lastSetGeneration.let { it != null && it != setGeneration }
        // The first frame: a ✕ or a workout start or finish before it (a routine started before
        // any telemetry arrived) was for a set this timer never saw, and must not hold off this one,
        // which may be counted only by hand (no board rep to clear it). Reps already on the counter
        // still don't arm it (step 2 makes them the baseline).
        if (lastSetGeneration == null) suppressed = false
        lastSetGeneration = setGeneration
        if (reps < lastRepCount || setEnded) {
            left.reset()
            right.reset()
            repBaseline = 0
            handCountedOff = false
            stopCountdown()
            suppressed = false
            generation++
        }

        // 2. A different lifter or exercise: forget the cable ranges, and don't let reps that
        // were already on the counter complete this set (they belong to someone/something else).
        // The very first frame counts as a change too: after an app restart mid-set, the reps
        // already on the counter were never seen by this timer.
        if (setKey != this.setKey) {
            if (this.setKey == null) {
                lastRepCount = reps
            } else {
                left.reset()
                right.reset()
                handCountedOff = false
                stopCountdown()
                generation++
            }
            repBaseline = reps
            this.setKey = setKey
            this.contextKey = contextKey
        }

        // 3. Different settings for the same set (step, weight, mode): restart the countdown only.
        if (contextKey != this.contextKey) {
            this.contextKey = contextKey
            stopCountdown()
            generation++
        }

        val l = frame.leftCable
        val r = frame.rightCable
        val weightOn = frame.weightEnabled
        // With the weight off the handles go slack (or retract to the arm): not part of the set.
        if (weightOn) {
            left.track(l.position)
            right.track(r.position)
        }

        // 4. A new rep re-arms (and restarts) the timer and closes the rep cycle.
        if (reps > lastRepCount) {
            left.newRep(l.position, weightOn)
            right.newRep(r.position, weightOn)
            stopCountdown()
            suppressed = false
            generation++
        }
        lastRepCount = reps

        val repsCounted = reps > repBaseline

        // 5. Turning the weight on or off restarts the countdown, and invalidates a fire that
        // hasn't been logged yet (it was decided under the other weight state). Turning it off with
        // reps held only by hand (none held by the board for this set, not even a baseline it
        // counted before this timer saw it) arms the weight-off countdown below as a counted rep
        // would; turning it on ends that.
        if (weightOn != prevWeightEnabled) {
            stopCountdown()
            generation++
            handCountedOff = !weightOn && reps == 0 && heldReps > 0
        }
        prevWeightEnabled = weightOn

        // Weight off only: with the weight on, the rest-zone check needs counted rep cycles anyway.
        val handCounted = !weightOn && handCountedOff && reps == 0 && heldReps > 0
        // Nothing to log (taken back to 0 by hand): no countdown, and no fire that would log
        // nothing and then hold the set off once a +1 brings a rep back.
        if (duration == 0 || !(repsCounted || handCounted) || heldReps <= 0 || suppressed) {
            stopCountdown()
            return false
        }
        // The setting changed mid-countdown: restart with the new length.
        if (countdown?.let { it.totalMs != duration * 1000L } == true) stopCountdown()

        if (!weightOn) {
            // 6a. Weight off with at least 1 rep: start right away.
            if (countdown == null) startCountdown(nowMs, duration, l.position, r.position)
        } else {
            // 6b. Weight on: only the cables used in this set matter. If neither traveled far
            // enough to tell where the bottom of the rep is, fail closed: no countdown under load.
            val useLeft = left.travel >= USED_TRAVEL_CM
            val useRight = right.travel >= USED_TRAVEL_CM
            if (!useLeft && !useRight) {
                stopCountdown()
                return false
            }

            if (countdown != null) {
                val leftMoved = useLeft && (!left.inRestZone(l.position) || moved(left, l.position))
                val rightMoved = useRight && (!right.inRestZone(r.position) || moved(right, r.position))
                if (leftMoved || rightMoved) stopCountdown()
            }

            if (countdown == null) {
                val leftAtRest = !useLeft ||
                    (abs(l.velocity) < STILL_VELOCITY && left.inRestZone(l.position))
                val rightAtRest = !useRight ||
                    (abs(r.velocity) < STILL_VELOCITY && right.inRestZone(r.position))
                if (leftAtRest && rightAtRest) {
                    val since = settleSinceMs ?: nowMs.also { settleSinceMs = it }
                    if (nowMs - since >= SETTLE_MS) {
                        startCountdown(nowMs, duration, l.position, r.position)
                    }
                } else {
                    settleSinceMs = null
                }
            }
        }

        // 7. Ran out: fire once, then stay quiet until the rep counter changes.
        val running = countdown
        if (running != null && nowMs >= running.endsAtMs) {
            stopCountdown()
            suppressed = true
            return true
        }
        return false
    }

    /**
     * Pulling the cable out again cancels; letting it retract (returning the handles) does not,
     * and the anchor follows it down so a later pull is measured from the new low point.
     */
    private fun moved(track: CableTrack, pos: Double): Boolean {
        if (track.anchor.isNaN()) return false
        if (pos < track.anchor) track.anchor = pos
        return pos - track.anchor > MOVE_RESET_CM
    }

    private fun startCountdown(nowMs: Long, durationSec: Int, leftPos: Double, rightPos: Double) {
        countdown = AutoCompleteCountdown(startedAtMs = nowMs, endsAtMs = nowMs + durationSec * 1000L)
        left.anchor = leftPos
        right.anchor = rightPos
        settleSinceMs = null
    }

    private fun stopCountdown() {
        countdown = null
        settleSinceMs = null
        left.anchor = Double.NaN
        right.anchor = Double.NaN
    }
}
