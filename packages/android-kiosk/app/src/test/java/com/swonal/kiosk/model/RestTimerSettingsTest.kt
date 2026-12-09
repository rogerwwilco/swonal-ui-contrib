package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RestTimerSettingsTest {

    @Test
    fun `defaults are today's behaviour - On, 60 s`() {
        assertEquals(RestTimerPrefs(enabled = true, defaultSec = 60), RestTimerPrefs())
        assertTrue(RestTimerSettings.parseEnabled(null))
        assertEquals(60, RestTimerSettings.parseDefaultSec(null))
        assertEquals(60, RestTimerSettings.parseDefaultSec("not a number"))
    }

    @Test
    fun `stored values are read back and normalized`() {
        assertFalse(RestTimerSettings.parseEnabled("0"))
        assertFalse(RestTimerSettings.parseEnabled(" false "))
        assertTrue(RestTimerSettings.parseEnabled("1"))
        assertEquals(30, RestTimerSettings.parseDefaultSec(" 30 "))
        assertEquals(0, RestTimerSettings.parseDefaultSec("0"))
        assertEquals(0, RestTimerSettings.normalizeSeconds(-5))
        assertEquals(600, RestTimerSettings.normalizeSeconds(5000))
        assertEquals(600, RestTimerSettings.parseDefaultSec("5000"))
    }

    @Test
    fun `Off means no rest after any set, routine or Free Lift`() {
        val off = RestTimerPrefs(enabled = false, defaultSec = 90)
        assertEquals(0, RestTimerSettings.restAfterSet(off, routineRestSec = 75))
        assertEquals(0, RestTimerSettings.restAfterSet(off, routineRestSec = null))
    }

    @Test
    fun `Free Lift uses the lifter's default`() {
        assertEquals(60, RestTimerSettings.restAfterSet(RestTimerPrefs(), routineRestSec = null))
        assertEquals(30, RestTimerSettings.restAfterSet(RestTimerPrefs(defaultSec = 30), routineRestSec = null))
        assertEquals(0, RestTimerSettings.restAfterSet(RestTimerPrefs(defaultSec = 0), routineRestSec = null))
    }

    @Test
    fun `a routine block's own rest wins while the timer is On`() {
        val prefs = RestTimerPrefs(defaultSec = 30)
        assertEquals(75, RestTimerSettings.restAfterSet(prefs, routineRestSec = 75))
        // A block set to no rest stays without one, whatever the default.
        assertEquals(0, RestTimerSettings.restAfterSet(prefs, routineRestSec = 0))
        assertEquals(0, RestTimerSettings.restAfterSet(prefs, routineRestSec = -3))
    }

    @Test
    fun `builder Rest button cycles through Off and wraps back to it`() {
        assertEquals(listOf(0, 30, 45, 60, 75, 90, 120, 180), RestTimerSettings.QUICK_CHOICES_SECONDS)
        var sec = 0
        val seen = mutableListOf<Int>()
        repeat(9) { sec = RestTimerSettings.nextBuilderRest(sec); seen += sec }
        assertEquals(listOf(30, 45, 60, 75, 90, 120, 180, 0, 30), seen)
        // A value from elsewhere (Hermes, the Companion) moves on to the next choice up.
        assertEquals(60, RestTimerSettings.nextBuilderRest(50))
        assertEquals(0, RestTimerSettings.nextBuilderRest(300))
        assertEquals("Rest Off", RestTimerSettings.builderLabel(0))
        assertEquals("Rest 75s", RestTimerSettings.builderLabel(75))
    }

    @Test
    fun `labels`() {
        assertEquals("None", RestTimerSettings.label(0))
        assertEquals("45 sec", RestTimerSettings.label(45))
        assertEquals("On", RestTimerSettings.enabledLabel(true))
        assertEquals("Off", RestTimerSettings.enabledLabel(false))
    }
}
