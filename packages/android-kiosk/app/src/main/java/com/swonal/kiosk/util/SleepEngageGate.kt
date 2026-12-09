package com.swonal.kiosk.util

/**
 * When [com.swonal.kiosk.ui.ScreenSleepController] releases the "asleep" engage block.
 *
 * The block must stay in force for as long as any sleep overlay is on screen: an overlay hides
 * WEIGHT OFF and swallows every touch. On wake an overlay can stay up for a while (it waits for
 * the backlight restore, see [BacklightOffPolicy.RESTORE_WAIT_MS]), and a new sleep can show
 * another overlay meanwhile. So the block is released only once no overlay is on screen: neither
 * the current one nor any that is still waiting to be dismissed.
 *
 * Main thread only. No android.* imports, so it runs in JVM unit tests.
 */
class SleepEngageGate(private val setBlocked: (Boolean) -> Unit) {
    private var overlayGeneration = 0

    /** Generations of overlays that are waking but still on screen. */
    private val dismissing = HashSet<Int>()

    /** True while the current overlay is on screen and not waking. */
    private var active = false

    /** True while any sleep overlay is on screen, asleep or still waking. */
    val overlayOnScreen: Boolean
        get() = active || dismissing.isNotEmpty()

    /** A sleep overlay is now on screen: block engaging. */
    fun overlayShown() {
        overlayGeneration++
        active = true
        setBlocked(true)
    }

    /** Waking with the overlay still up: the block stays. Pass the result to [overlayDismissed]. */
    fun wakeStarted(): Int {
        active = false
        dismissing.add(overlayGeneration)
        return overlayGeneration
    }

    /** The overlay from [wakeStarted] is gone: release the block once no overlay is on screen. */
    fun overlayDismissed(token: Int) {
        if (!dismissing.remove(token)) return
        if (!overlayOnScreen) setBlocked(false)
    }

    /**
     * Waking (or giving up on sleeping) with no overlay, e.g. a stop that interrupted sleepNow:
     * release the block, unless an overlay is still on screen (then [overlayDismissed] releases it).
     */
    fun releaseWithoutOverlay() {
        if (!overlayOnScreen) setBlocked(false)
    }
}
