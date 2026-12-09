package com.swonal.kiosk.ui

import com.swonal.kiosk.ui.StockLayoutGrowth.Change
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StockLayoutGrowthTest {
    @Test
    fun `requested growth falls back then returns after layout space changes`() {
        val growth = StockLayoutGrowth()
        var fits = true
        var space = intArrayOf(640, 1000, 0)
        fun layout() = growth.afterLayout({ true }, { fits }, { space })
        assertEquals(Change.GROW, layout())
        assertEquals(Change.NONE, layout())

        fits = false
        space = intArrayOf(640, 1000, 1)
        assertEquals(Change.FALL_BACK, layout())
        assertEquals(Change.NONE, layout())
        assertEquals(Change.NONE, layout())

        fits = true
        space = intArrayOf(640, 1000, 0)
        assertEquals(Change.GROW, layout())
        assertEquals(Change.NONE, layout())
    }

    @Test
    fun `growth waits for permission and a trial is withdrawn if permission changes before drawing`() {
        val growth = StockLayoutGrowth()
        var permitted = false
        fun layout() = growth.afterLayout({ permitted }, { true }, { intArrayOf(640, 1000) })
        assertEquals(Change.NONE, layout())
        assertTrue(growth.waitingForPermission)
        permitted = true
        assertEquals(Change.GROW, layout())
        permitted = false
        assertEquals(Change.FALL_BACK, layout())
        permitted = true
        assertEquals(Change.GROW, layout())
        assertEquals(Change.NONE, layout())
    }
}
