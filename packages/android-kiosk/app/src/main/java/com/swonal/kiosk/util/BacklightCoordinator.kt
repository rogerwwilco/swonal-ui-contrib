package com.swonal.kiosk.util

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sleep, wake and the awake watchdog for [BacklightOff], for
 * [com.swonal.kiosk.ui.ScreenSleepController] (through `com.swonal.kiosk.ui.ScreenBacklight`).
 *
 * Everything that touches the backlight runs on [worker]: one thread, tasks in order, so a
 * turn-off, its re-checks, a restore and the watchdog never overlap and root commands never run on
 * the main thread. [sleep], [wake], [started] and [stopped] are called on the main thread.
 *
 * The watchdog: whenever no sleep overlay is up and the display is on, it reads the node without
 * root on a wake and a start, then every [BacklightOffPolicy.WATCH_FAST_MS] while a restore is owed
 * or within [BacklightOffPolicy.WATCH_SOON_MS] of the wake or start, then every
 * [BacklightOffPolicy.WATCH_SLOW_MS] while the kiosk is in the foreground. A 0 is put back as root
 * ([BacklightOff.watch]). So however a zero write and a recovery interleave (a write that lands late,
 * an earlier sleep's turn-off that finishes after a wake, a restore that failed), an awake kiosk
 * with a dark backlight is fixed at its next read. It stops while asleep and starts again on wake.
 *
 * No android.* imports, so the scheduling runs in JVM unit tests with a fake clock.
 */
class BacklightCoordinator(
    private val backlight: BacklightOff,
    /** The backlight worker: one thread, tasks in order. */
    private val worker: Scheduler,
    /** The main thread. */
    private val main: Scheduler,
    /** A monotonic clock in ms. */
    private val clock: () -> Long,
    /** Whether the display is on (Android's own screen-off writes 0 to the backlight too). */
    private val displayOn: () -> Boolean,
    private val log: (String, Throwable?) -> Unit
) {
    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit)
    }

    /** Bumped by every [sleep] and [wake]; queued sleep work for an older session does nothing. */
    private val session = AtomicInteger(0)

    /** Bumped by every watchdog (re)start and every [sleep]; an older watchdog chain ends. */
    private val watchGeneration = AtomicInteger(0)

    /** Hosts (activities) between [started] and [stopped]. */
    private val foreground = AtomicInteger(0)

    @Volatile
    var asleep = false
        private set

    /** True from a [sleep] that may turn the backlight off until the next [wake]. */
    @Volatile
    private var armed = false

    /** The setting, as of the last [sleep] or [started]. */
    @Volatile
    private var featureEnabled = false

    /** The watchdog reads fast until then ([clock] ms). */
    @Volatile
    private var soonUntil = 0L

    /** The sleep overlay is up: after it settles, turn the backlight off (if [enabled] and possible). */
    fun sleep(enabled: Boolean) {
        val id = session.incrementAndGet()
        watchGeneration.incrementAndGet()
        featureEnabled = enabled
        asleep = true
        armed = false
        if (!enabled || backlight.unavailable) return
        armed = true
        worker.schedule(BacklightOffPolicy.SETTLE_MS) {
            if (session.get() == id && backlight.turnOff()) scheduleRecheck(id, 0)
        }
    }

    private fun scheduleRecheck(id: Int, index: Int) {
        worker.schedule(BacklightOffPolicy.recheckDelayMs(index, backlight.directReadable)) {
            if (session.get() == id && asleep) {
                backlight.recheck(stillAsleep = true)
                scheduleRecheck(id, index + 1)
            }
        }
    }

    /**
     * Waking: restores the backlight first (if this sleep may have turned it off, or an earlier one
     * still owes a restore), then runs [then] on the main thread. [then] runs at once when there is
     * nothing to restore, and never later than [BacklightOffPolicy.RESTORE_WAIT_MS]. Starts the
     * watchdog either way; its first run is queued on the worker after any work still running there.
     */
    fun wake(then: () -> Unit) {
        session.incrementAndGet()
        asleep = false
        val wasArmed = armed
        armed = false
        if (!BacklightOffPolicy.restoreOnWake(wasArmed, backlight.restoreValue != null)) {
            startWatchdog()
            then()
            return
        }
        val done = AtomicBoolean(false)
        val finish = { if (done.compareAndSet(false, true)) then() }
        main.schedule(BacklightOffPolicy.RESTORE_WAIT_MS, finish)
        worker.schedule(0) {
            runCatching { backlight.restore() }.onFailure { log("backlight restore failed", it) }
            main.schedule(0, finish)
        }
        startWatchdog()
    }

    /** A host activity started (or resumed into the foreground). Starts the watchdog when awake. */
    fun started(enabled: Boolean) {
        featureEnabled = enabled
        foreground.incrementAndGet()
        if (!asleep) startWatchdog()
    }

    /** A host activity stopped. The watchdog keeps its fast reads, then ends with no host left. */
    fun stopped() {
        foreground.decrementAndGet()
    }

    private fun startWatchdog() {
        val generation = watchGeneration.incrementAndGet()
        soonUntil = clock() + BacklightOffPolicy.WATCH_SOON_MS
        worker.schedule(0) { watchRun(generation, 0) }
    }

    private fun watchRun(generation: Int, rootStreak: Int) {
        if (generation != watchGeneration.get() || asleep) return
        if (!displayOn()) {
            // Display off (power button): Android holds the backlight at 0 itself. Look again later.
            if (foreground.get() > 0) worker.schedule(BacklightOffPolicy.WATCH_SLOW_MS) { watchRun(generation, rootStreak) }
            return
        }
        val soon = clock() < soonUntil
        val result = runCatching { backlight.watch(asleep, featureEnabled) }
            .getOrElse { log("backlight watchdog failed", it); WatchResult.DARK }
        val direct = backlight.directReadable == true
        val streak = when {
            result == WatchResult.LIT -> 0
            result == WatchResult.RESTORED && direct -> 0
            else -> rootStreak + 1
        }
        val delay = BacklightOffPolicy.watchDelayMs(
            result, direct, streak, backlight.restoreOwed(), soon, foreground.get() > 0
        ) ?: return
        worker.schedule(delay) { watchRun(generation, streak) }
    }
}
