package com.swonal.kiosk.util

import android.content.Context
import android.provider.Settings
import android.view.Window
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

/**
 * Pure brightness conversion & rooted Tonal V1 screen brightness control (API 23 safe).
 *
 * Clamped to [MIN_PERCENT]..[MAX_PERCENT] (5%..100%) so the user can never accidentally
 * black out the wall display with the slider.
 */
object ScreenBrightnessControl {
    const val MIN_PERCENT = 5
    const val MAX_PERCENT = 100
    const val DEFAULT_PERCENT = 85

    fun clampPercent(pct: Int): Int = pct.coerceIn(MIN_PERCENT, MAX_PERCENT)

    /** Maps 5..100% -> 13..255 for Android `Settings.System.SCREEN_BRIGHTNESS`. */
    fun percentToSystemValue(pct: Int): Int {
        val clamped = clampPercent(pct)
        return ((clamped / 100.0) * 255.0).roundToInt().coerceIn(13, 255)
    }

    /** Maps 0..255 system brightness -> 5..100%. */
    fun systemValueToPercent(sysVal: Int): Int {
        val clamped = sysVal.coerceIn(0, 255)
        return clampPercent(((clamped / 255.0) * 100.0).roundToInt())
    }

    /** Maps 5..100% -> 0.05f..1.0f for `WindowManager.LayoutParams.screenBrightness`. */
    fun percentToWindowAlpha(pct: Int): Float = clampPercent(pct) / 100f

    /** Root shell command to switch off auto-brightness and persist exact system brightness. */
    fun systemBrightnessCommand(pct: Int): String {
        val sysVal = percentToSystemValue(pct)
        return "settings put system screen_brightness_mode 0; settings put system screen_brightness $sysVal"
    }

    /** Applies brightness immediately to the current Activity/Dialog window (UI thread). */
    fun applyToWindow(window: Window?, pct: Int) {
        if (window == null) return
        val lp = window.attributes
        val target = percentToWindowAlpha(pct)
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            window.attributes = lp
        }
    }

    /** Reads the current Android system brightness (0..255) as a 5..100% value, or [fallbackPct]. */
    fun readSystemPercent(context: Context, fallbackPct: Int = DEFAULT_PERCENT): Int {
        return try {
            val raw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            systemValueToPercent(raw)
        } catch (_: Throwable) {
            clampPercent(fallbackPct)
        }
    }

    private val persistLock = Mutex()

    /** Persists brightness system-wide via root so it survives dialogs, sleep/wake, and reboots. */
    suspend fun persistSystemBrightness(pct: Int): RootShell.CommandResult =
        persistLock.withLock { RootShell.run(systemBrightnessCommand(pct)) }
}
