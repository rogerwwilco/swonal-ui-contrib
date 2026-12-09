package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.pow

class AwardColorsTest {

    private fun luminance(c: Int): Double {
        fun lin(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    }

    private fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /**
     * The card as it shows: the dialog color at its own alpha times the overlay's card fill alpha
     * (0.94), over the canvas.
     */
    private fun card(p: SwonalPalette): Int {
        val a = ((p.bgDialog ushr 24) and 0xFF) / 255.0 * 0.94
        fun ch(shift: Int): Int {
            val top = (p.bgDialog shr shift) and 0xFF
            val under = (p.bgCanvas shr shift) and 0xFF
            return Math.round(top * a + under * (1 - a)).toInt()
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    @Test
    fun `gold is the celebration gold the PR confetti always used`() {
        assertEquals(0xFFFFC94D.toInt(), AwardColors.GOLD)
    }

    @Test
    fun `gold ink is plain gold on dark and the accent-ink mix on light`() {
        assertEquals(AwardColors.GOLD, AwardColors.goldInk(isDark = true))
        assertEquals(ColorMath.mixAccentInkLight(AwardColors.GOLD), AwardColors.goldInk(isDark = false))
    }

    @Test
    fun `gold ink reads on the award card in both themes`() {
        // The gold text is bold and at least 20 dp: WCAG large text, 3:1.
        val light = SwonalThemeTokens.resolve("light", "#00F0FF", systemNight = false)
        val dark = SwonalThemeTokens.resolve("dark", "#00F0FF", systemNight = true)
        val onLight = contrast(AwardColors.goldInk(light.isDark), card(light))
        val onDark = contrast(AwardColors.goldInk(dark.isDark), card(dark))
        assertTrue(onLight >= 3.0, "light contrast $onLight")
        assertTrue(onDark >= 3.0, "dark contrast $onDark")
        // Plain gold on the light card would not.
        assertTrue(contrast(AwardColors.GOLD, card(light)) < 3.0)
    }

    @Test
    fun `the shine is translucent white`() {
        assertEquals(0xFFFFFF, AwardColors.SHINE and 0xFFFFFF)
        val a = (AwardColors.SHINE ushr 24) and 0xFF
        assertTrue(a in 1..254, "alpha $a")
    }
}
