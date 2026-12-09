package com.swonal.kiosk.net

import com.swonal.kiosk.model.CoachConfig
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** When the AI coach bar can show (and so when the Workout Screen setting for it applies). */
class KioskUiStateCoachTest {

    private fun state(cfg: CoachConfig?) = KioskUiState(coachConfig = cfg)

    @Test
    fun `no coach config means no coach`() {
        assertFalse(state(null).coachConfigured)
    }

    @Test
    fun `the built-in local coach alone is not a configured coach`() {
        assertFalse(state(CoachConfig()).coachConfigured)
        assertFalse(state(CoachConfig(provider = "local", baseUrl = "  ")).coachConfigured)
    }

    @Test
    fun `a cloud provider, an API key or a base URL each count as configured`() {
        assertTrue(state(CoachConfig(provider = "openai")).coachConfigured)
        assertTrue(state(CoachConfig(provider = "local", hasApiKey = true)).coachConfigured)
        assertTrue(state(CoachConfig(provider = "local", baseUrl = "http://192.168.1.5:11434")).coachConfigured)
    }
}
