package com.swonal.kiosk.util

import com.swonal.kiosk.receiver.BootPlanner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SystemControlsTest {

    @Test
    fun `screen brightness clamps safely to 5 through 100 percent`() {
        assertEquals(5, ScreenBrightnessControl.clampPercent(-20))
        assertEquals(5, ScreenBrightnessControl.clampPercent(0))
        assertEquals(5, ScreenBrightnessControl.clampPercent(4))
        assertEquals(50, ScreenBrightnessControl.clampPercent(50))
        assertEquals(100, ScreenBrightnessControl.clampPercent(100))
        assertEquals(100, ScreenBrightnessControl.clampPercent(150))
    }

    @Test
    fun `screen brightness maps percentage to Android system 0-255 and window alpha`() {
        assertEquals(13, ScreenBrightnessControl.percentToSystemValue(5))
        assertEquals(128, ScreenBrightnessControl.percentToSystemValue(50))
        assertEquals(255, ScreenBrightnessControl.percentToSystemValue(100))

        assertEquals(0.05f, ScreenBrightnessControl.percentToWindowAlpha(0), 0.001f)
        assertEquals(0.85f, ScreenBrightnessControl.percentToWindowAlpha(85), 0.001f)
        assertEquals(1.0f, ScreenBrightnessControl.percentToWindowAlpha(120), 0.001f)

        assertEquals(5, ScreenBrightnessControl.systemValueToPercent(0))
        assertEquals(50, ScreenBrightnessControl.systemValueToPercent(128))
        assertEquals(100, ScreenBrightnessControl.systemValueToPercent(255))
    }

    @Test
    fun `system brightness root command disables auto brightness and sets exact value`() {
        val cmd = ScreenBrightnessControl.systemBrightnessCommand(75)
        assertTrue(cmd.contains("settings put system screen_brightness_mode 0"))
        assertTrue(cmd.contains("settings put system screen_brightness 191"))
    }

    @Test
    fun `stock tonal disable and enable commands cover app, launcher, and mcb service`() {
        val disableCmd = StockTonalControl.commandFor(disabled = true)
        assertTrue(disableCmd.contains(BootPlanner.EXIT_TONAL_KIOSK))
        assertTrue(disableCmd.contains("pm disable ${BootPlanner.STOCK_APP_PACKAGE}"))
        assertTrue(disableCmd.contains("pm disable ${BootPlanner.LEGACY_STOCK_APP_PACKAGE}"))
        assertTrue(disableCmd.contains("pm disable ${StockTonalControl.STOCK_LAUNCHER_PACKAGE}"))
        assertTrue(disableCmd.contains("pm disable ${BootPlanner.MCB_SERVICE_PACKAGE}"))

        val enableCmd = StockTonalControl.commandFor(disabled = false)
        assertTrue(enableCmd.contains("pm enable ${BootPlanner.STOCK_APP_PACKAGE}"))
        assertTrue(enableCmd.contains("pm enable ${StockTonalControl.STOCK_LAUNCHER_PACKAGE}"))
        assertTrue(enableCmd.contains("pm enable ${BootPlanner.MCB_SERVICE_PACKAGE}"))
        assertTrue(enableCmd.contains("exit \$rc"))
    }

    @Test
    fun `BootPlanner does not re-enable stock when stockTonalDisabled is true`() {
        val plan = BootPlanner.plan(
            daemon = com.swonal.kiosk.receiver.DaemonPresence.INSTALLED,
            takeOverMotor = false,
            keepWifiAdb = false,
            stockTonalDisabled = true
        )
        assertEquals(com.swonal.kiosk.receiver.MotorBootOutcome.TAKEN_OVER, plan.motorOutcome)
        assertTrue(BootPlanner.RETURN_MOTOR_TO_STOCK !in plan.afterKioskExit)
    }
}
