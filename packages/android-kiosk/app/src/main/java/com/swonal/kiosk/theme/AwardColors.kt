package com.swonal.kiosk.theme

import com.swonal.kiosk.model.ColorMath

/**
 * The celebration gold (PR sparkle and awards), defined once with its dark and light variants.
 * [GOLD] is a fill (confetti, sparkle, the medal) and looks the same on both themes; [goldInk] is
 * for text and strokes on a card and goes through [ColorMath.mixAccentInkLight] on light, like the
 * palette's accent ink (AGENTS.md §4).
 */
object AwardColors {
    const val GOLD: Int = 0xFFFFC94D.toInt()

    /** The medal's shine: white at about 60%. */
    const val SHINE: Int = 0x96FFFFFF.toInt()

    /** Gold for text and strokes: plain gold on dark, darkened for contrast on light. */
    fun goldInk(isDark: Boolean): Int = if (isDark) GOLD else ColorMath.mixAccentInkLight(GOLD)
}
