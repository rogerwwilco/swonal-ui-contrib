package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class StockElementLayoutTest {
    @Test fun `stock size remains explicit inside a compact parent after restart`() {
        val parents = mapOf("telemetryStrip" to ElementAppearance(75))
        val choices = parents.editElement("velocityColumn", ElementAppearance.STOCK, listOf("telemetryStrip"))
        val saved = WorkoutLayout.DEFAULT.withElements("light", choices)
        val restored = WorkoutLayoutCodec.decode(WorkoutLayoutCodec.encode(saved))
        assertEquals(ElementAppearance.STOCK, restored.elements("light")["velocityColumn"])
    }

    @Test fun `larger readout remains enlarged after minimize restore and cold launch`() {
        val path = listOf("setControlDeck")
        val hidden = emptyMap<String, ElementAppearance>().editElement("tvCompletedReps", ElementAppearance(125, true), path)
        val before = WorkoutLayout.DEFAULT.withElements("system", hidden)
        val readBack = WorkoutLayoutCodec.decode(WorkoutLayoutCodec.encode(before)).elements("system")
        val restored = readBack.editElement("tvCompletedReps", readBack.getValue("tvCompletedReps").copy(minimized = false), path)
        assertEquals(ElementAppearance(125), restored["tvCompletedReps"])
    }

    @Test fun `restoring nested element opens ancestors and preserves sibling and saved sizes`() {
        val before = mapOf(
            "musicDock" to ElementAppearance(75, true),
            "albumArtFrame" to ElementAppearance(90, true),
            "ivAlbumArt" to ElementAppearance(75, true),
            "musicProgressBar" to ElementAppearance(90, true)
        )
        val after = before.editElement("ivAlbumArt", ElementAppearance(75), listOf("musicDock", "albumArtFrame"))
        assertEquals(ElementAppearance(75), after["musicDock"])
        assertEquals(ElementAppearance(90), after["albumArtFrame"])
        assertEquals(ElementAppearance(75), after["ivAlbumArt"])
        assertEquals(before["musicProgressBar"], after["musicProgressBar"])
        assertTrue(before.getValue("musicDock").minimized)
    }

    @Test fun `old stored cards survive adding element choices and cold decoding preserves both themes`() {
        val legacy = WorkoutLayoutCodec.decode("""{"v":1,"cards":{"upNext":{"mode":"compact"}}}""")
        val dark = mapOf("tvCompletedReps" to ElementAppearance(75))
        val light = mapOf("tvCompletedReps" to ElementAppearance(90, true))
        val updated = legacy.withElements("dark", dark).withElements("light", light)
        val restored = WorkoutLayoutCodec.decode(WorkoutLayoutCodec.encode(updated))
        assertEquals(dark, restored.elements("dark"))
        assertEquals(light, restored.elements("light"))
        assertEquals(CardMode.COMPACT, restored.modeOf(WorkoutCard.UP_NEXT))
        assertEquals(light, restored.withElements("dark", emptyMap()).elements("light"))
        assertEquals(dark, restored.cycle(WorkoutCard.COACH).elements("dark"))
        assertEquals(legacy, restored.withElements("light", emptyMap()).withElements("dark", emptyMap()))
    }

    @Test fun `resizing a descendant does not reopen a minimized panel or hide it after restoring the panel`() {
        val hidden = mapOf("musicDock" to ElementAppearance(90, true))
        val resized = hidden.editElement("tvTrackTitle", ElementAppearance(125), listOf("musicDock"), restore = false)
        assertEquals(hidden["musicDock"], resized["musicDock"])
        val restored = resized.editElement("musicDock", ElementAppearance(90), emptyList())
        assertEquals(ElementAppearance(125), restored["tvTrackTitle"])
    }

    @Test fun `bad stored sizes do not erase neighboring choices`() {
        val raw = """{"v":1,"cards":{},"elements":{"dark":{"tvExerciseTitle":999,"ivAlbumArt":-75,"tvRepsLabel":-100}}}"""
        val dark = WorkoutLayoutCodec.decode(raw).elements("dark")
        assertEquals(setOf("ivAlbumArt", "tvRepsLabel"), dark.keys)
        assertEquals(ElementAppearance(100, true), dark["tvRepsLabel"])
    }

    @Test fun `pending personalized layout waits for weight off and survives encoding`() {
        val layout = WorkoutLayout.DEFAULT.withElements("system", mapOf("velocityColumn" to ElementAppearance(90, true)))
        val restored = WorkoutLayoutCodec.decode(WorkoutLayoutCodec.encode(layout))
        val gate = WorkoutLayoutGate()
        assertFalse(gate.offer(restored, weightEngaged = true))
        assertEquals(WorkoutLayout.DEFAULT, gate.applied)
        assertTrue(gate.offer(restored, weightEngaged = false))
        assertEquals(layout, gate.applied)
    }
}
