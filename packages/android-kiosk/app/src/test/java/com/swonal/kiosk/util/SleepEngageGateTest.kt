package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SleepEngageGateTest {

    private var blocked = false
    private val gate = SleepEngageGate { blocked = it }

    @Test
    fun `engaging stays blocked while the waking overlay is still on screen`() {
        gate.overlayShown()
        assertTrue(blocked)
        val token = gate.wakeStarted()
        assertTrue(blocked, "the overlay still hides WEIGHT OFF while the backlight comes back")
        gate.overlayDismissed(token)
        assertFalse(blocked)
    }

    @Test
    fun `a wake with no overlay releases the block`() {
        blocked = true // sleepNow blocked engaging, then a stop interrupted it before the overlay
        gate.releaseWithoutOverlay()
        assertFalse(blocked)
    }

    @Test
    fun `a wake with no overlay waits for an overlay that is still being dismissed`() {
        gate.overlayShown()
        val token = gate.wakeStarted()
        gate.releaseWithoutOverlay() // e.g. the kiosk stops during the restore wait
        assertTrue(blocked)
        gate.overlayDismissed(token)
        assertFalse(blocked)
    }

    @Test
    fun `the block holds until every overlay is gone, whichever is dismissed first`() {
        gate.overlayShown()
        val first = gate.wakeStarted() // still waiting for its backlight restore
        gate.overlayShown() // asleep again meanwhile
        val second = gate.wakeStarted()
        gate.overlayDismissed(second) // e.g. this sleep never touched the backlight
        assertTrue(blocked, "the first overlay still covers WEIGHT OFF")
        assertTrue(gate.overlayOnScreen)
        gate.overlayDismissed(first)
        assertFalse(blocked)
        assertFalse(gate.overlayOnScreen)
    }

    @Test
    fun `an overlay counts as on screen while asleep and while waking`() {
        assertFalse(gate.overlayOnScreen)
        gate.overlayShown()
        assertTrue(gate.overlayOnScreen)
        val token = gate.wakeStarted()
        assertTrue(gate.overlayOnScreen, "the tick still turns weight off in this window")
        gate.overlayDismissed(token)
        assertFalse(gate.overlayOnScreen)
        gate.overlayDismissed(token) // a repeated dismissal changes nothing
        assertFalse(blocked)
    }

    @Test
    fun `a late dismissal doesn't release the block of a newer overlay`() {
        gate.overlayShown()
        val old = gate.wakeStarted()
        gate.overlayShown() // asleep again before the old overlay went away
        gate.overlayDismissed(old)
        assertTrue(blocked)
        val current = gate.wakeStarted()
        gate.overlayDismissed(current)
        assertFalse(blocked)
    }
}
