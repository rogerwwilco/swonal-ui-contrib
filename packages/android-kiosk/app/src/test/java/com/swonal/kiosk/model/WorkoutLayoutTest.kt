package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Per-profile workout-screen layout: defaults, the safety allow-list, the stored form and its fallbacks. */
class WorkoutLayoutTest {

    @Test
    fun `the default layout is today's screen for every card`() {
        val layout = WorkoutLayout.DEFAULT
        assertTrue(layout.isDefault)
        WorkoutCard.values().forEach { card ->
            assertEquals(CardMode.SHOWN, card.defaultMode, card.wire)
            assertEquals(CardMode.SHOWN, layout.modeOf(card), card.wire)
        }
        assertEquals("""{"v":1,"cards":{}}""", WorkoutLayoutCodec.encode(layout))
    }

    @Test
    fun `only the optional cards have a setting`() {
        assertEquals(
            setOf("lastTime", "prLine", "symmetry", "velocity", "upNext", "coach", "audio"),
            WorkoutCard.values().map { it.wire }.toSet()
        )
        WorkoutCard.values().forEach { card ->
            val overlap = card.views intersect WorkoutCard.SAFETY_SPINE_VIEWS
            assertTrue(overlap.isEmpty(), "${card.wire} reaches safety views $overlap")
        }
        // No card name is a spine view either (e.g. a future "loadDialView" card)
        val wires = WorkoutCard.values().map { it.wire }.toSet()
        assertTrue((wires intersect WorkoutCard.SAFETY_SPINE_VIEWS).isEmpty())
    }

    @Test
    fun `no mode makes a card bigger than today`() {
        WorkoutCard.values().forEach { card ->
            card.modes.forEach { mode ->
                assertTrue(mode.footprint <= card.defaultMode.footprint, "${card.wire}: ${mode.wire}")
            }
            assertEquals(card.modes.size, card.modes.toSet().size, "${card.wire} lists a mode twice")
        }
    }

    @Test
    fun `a card only takes the modes it offers`() {
        assertThrows(IllegalArgumentException::class.java) {
            WorkoutLayout.DEFAULT.with(WorkoutCard.LAST_TIME, CardMode.COMPACT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WorkoutLayout.DEFAULT.with(WorkoutCard.UP_NEXT, CardMode.BUTTON)
        }
        // Built from a map, an unoffered mode is dropped and the card stays at its default
        val built = WorkoutLayout.of(mapOf(WorkoutCard.COACH to CardMode.BUTTON, WorkoutCard.UP_NEXT to CardMode.HIDDEN))
        assertEquals(CardMode.SHOWN, built.modeOf(WorkoutCard.COACH))
        assertEquals(CardMode.HIDDEN, built.modeOf(WorkoutCard.UP_NEXT))
    }

    @Test
    fun `cycling walks the card's modes and wraps back to the default`() {
        var layout = WorkoutLayout.DEFAULT
        val seen = mutableListOf<CardMode>()
        repeat(4) {
            layout = layout.cycle(WorkoutCard.AUDIO)
            seen += layout.modeOf(WorkoutCard.AUDIO)
        }
        assertEquals(listOf(CardMode.BUTTON, CardMode.HIDDEN, CardMode.SHOWN, CardMode.BUTTON), seen)
        assertEquals(WorkoutLayout.DEFAULT, WorkoutLayout.DEFAULT.cycle(WorkoutCard.COACH).cycle(WorkoutCard.COACH))
    }

    @Test
    fun `setting a card back to its default is the default layout`() {
        val layout = WorkoutLayout.DEFAULT.with(WorkoutCard.PR_LINE, CardMode.HIDDEN).with(WorkoutCard.PR_LINE, CardMode.SHOWN)
        assertTrue(layout.isDefault)
        assertEquals(WorkoutLayout.DEFAULT, layout)
        assertEquals(WorkoutLayout.DEFAULT.hashCode(), layout.hashCode())
    }

    @Test
    fun `every mode of every card survives a save and load`() {
        WorkoutCard.values().forEach { card ->
            card.modes.forEach { mode ->
                val layout = WorkoutLayout.DEFAULT.with(card, mode)
                assertEquals(layout, WorkoutLayoutCodec.decode(WorkoutLayoutCodec.encode(layout)), "${card.wire}=${mode.wire}")
            }
        }
        val mixed = WorkoutLayout.DEFAULT
            .with(WorkoutCard.AUDIO, CardMode.BUTTON)
            .with(WorkoutCard.UP_NEXT, CardMode.COMPACT)
            .with(WorkoutCard.VELOCITY, CardMode.HIDDEN)
        val json = WorkoutLayoutCodec.encode(mixed)
        assertEquals(
            """{"v":1,"cards":{"velocity":{"mode":"hidden"},"upNext":{"mode":"compact"},"audio":{"mode":"button"}}}""",
            json
        )
        assertEquals(mixed, WorkoutLayoutCodec.decode(json))
    }

    @Test
    fun `anything unreadable falls back to today's layout`() {
        listOf(
            null,
            "",
            "   ",
            "not json",
            "{",
            "[]",
            "42",
            """{"cards":{"upNext":{"mode":"hidden"}}}""",               // no version
            """{"v":"1","cards":{"upNext":{"mode":"hidden"}}}""",       // version as text
            """{"v":2,"cards":{"upNext":{"mode":"hidden"}}}""",         // a newer format
            """{"v":0,"cards":{"upNext":{"mode":"hidden"}}}""",
            """{"v":1,"cards":["upNext"]}""",                           // wrong shape
            """{"v":1}""",
            """{"v":1,"cards":{"upNext":"hidden"}}""",                  // mode not in an object
            """{"v":1,"cards":{"upNext":{"mode":2}}}"""                 // mode not text
        ).forEach { raw ->
            assertEquals(WorkoutLayout.DEFAULT, WorkoutLayoutCodec.decode(raw), raw.toString())
        }
        val huge = """{"v":1,"cards":{"upNext":{"mode":"hidden"}},"pad":"${"x".repeat(WorkoutLayoutCodec.MAX_CHARS)}"}"""
        assertEquals(WorkoutLayout.DEFAULT, WorkoutLayoutCodec.decode(huge))
    }

    @Test
    fun `unknown cards and modes are skipped and the rest is kept`() {
        val raw = """{"v":1,"extra":true,"cards":{
            "loadDialView":{"mode":"hidden"},
            "weightOff":{"mode":"hidden"},
            "upNext":{"mode":"hidden"},
            "coach":{"mode":"tiny"},
            "lastTime":{"mode":"compact"},
            "audio":{"mode":"button","slot":"topBar"}
        }}"""
        val layout = WorkoutLayoutCodec.decode(raw)
        assertEquals(CardMode.HIDDEN, layout.modeOf(WorkoutCard.UP_NEXT))
        assertEquals(CardMode.BUTTON, layout.modeOf(WorkoutCard.AUDIO))
        assertEquals(CardMode.SHOWN, layout.modeOf(WorkoutCard.COACH))
        assertEquals(CardMode.SHOWN, layout.modeOf(WorkoutCard.LAST_TIME))
        assertEquals(listOf(WorkoutCard.UP_NEXT, WorkoutCard.AUDIO), layout.changedCards())
    }

    // --- Weight-off gating ---

    private val hideUpNext = WorkoutLayout.DEFAULT.with(WorkoutCard.UP_NEXT, CardMode.HIDDEN)
    private val audioButton = WorkoutLayout.DEFAULT.with(WorkoutCard.AUDIO, CardMode.BUTTON)

    @Test
    fun `a change with the weight off applies at once`() {
        val gate = WorkoutLayoutGate()
        assertTrue(gate.offer(hideUpNext, weightEngaged = false))
        assertEquals(hideUpNext, gate.applied)
        assertNull(gate.pending)
        assertFalse(gate.offer(hideUpNext, weightEngaged = false), "same layout again is not a change")
    }

    @Test
    fun `a change made mid-set waits for the weight to go off`() {
        val gate = WorkoutLayoutGate()
        assertFalse(gate.offer(hideUpNext, weightEngaged = true))
        assertEquals(WorkoutLayout.DEFAULT, gate.applied)
        assertEquals(hideUpNext, gate.pending)
        // Further frames with the weight still on change nothing
        assertFalse(gate.offer(hideUpNext, weightEngaged = true))
        assertEquals(WorkoutLayout.DEFAULT, gate.applied)
        // Weight off: now it applies
        assertTrue(gate.offer(hideUpNext, weightEngaged = false))
        assertEquals(hideUpNext, gate.applied)
        assertNull(gate.pending)
    }

    @Test
    fun `the newest wish wins and changing back mid-set cancels the wait`() {
        val gate = WorkoutLayoutGate()
        gate.offer(hideUpNext, weightEngaged = true)
        gate.offer(audioButton, weightEngaged = true)
        assertEquals(audioButton, gate.pending)
        assertTrue(gate.offer(audioButton, weightEngaged = false))
        assertEquals(audioButton, gate.applied)

        gate.offer(WorkoutLayout.DEFAULT, weightEngaged = true)
        assertEquals(WorkoutLayout.DEFAULT, gate.pending)
        assertFalse(gate.offer(audioButton, weightEngaged = true), "back to what's shown: nothing to do")
        assertNull(gate.pending)
        assertEquals(audioButton, gate.applied)
    }

    @Test
    fun `a kiosk that starts mid-set shows today's layout until the weight is off`() {
        val gate = WorkoutLayoutGate()
        assertFalse(gate.offer(audioButton, weightEngaged = true))
        assertEquals(WorkoutLayout.DEFAULT, gate.applied)
        assertTrue(gate.offer(audioButton, weightEngaged = false))
    }

    @Test
    fun `a lifter switch mid-set keeps the screen until the weight is off`() {
        val gate = WorkoutLayoutGate()
        gate.offer(hideUpNext, weightEngaged = false)          // lifter A
        assertFalse(gate.offer(WorkoutLayout.DEFAULT, weightEngaged = true)) // Work-In hands over to B mid-set
        assertEquals(hideUpNext, gate.applied)
        assertTrue(gate.offer(WorkoutLayout.DEFAULT, weightEngaged = false))
        assertEquals(WorkoutLayout.DEFAULT, gate.applied)
    }

    @Test
    fun `a coach set up or removed mid-set shows or hides the bar only once the weight is off`() {
        val coachBar = WeightOffGate(false)
        // Saved while the weight is on (or not yet confirmed off): the bar stays as shown
        assertFalse(coachBar.offer(true, weightEngaged = true))
        assertFalse(coachBar.applied)
        assertEquals(true, coachBar.pending)
        // Weight confirmed off: it shows
        assertTrue(coachBar.offer(true, weightEngaged = false))
        assertTrue(coachBar.applied)
        assertNull(coachBar.pending)
        // Removed mid-set: still shown until the weight is off
        assertFalse(coachBar.offer(false, weightEngaged = true))
        assertTrue(coachBar.applied)
        assertEquals(false, coachBar.pending)
        assertTrue(coachBar.offer(false, weightEngaged = false))
        assertFalse(coachBar.applied)
        assertNull(coachBar.pending)
    }
}
