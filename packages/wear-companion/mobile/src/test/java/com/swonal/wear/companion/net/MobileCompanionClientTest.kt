package com.swonal.wear.companion.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class MobileCompanionClientTest {

    @Test
    fun `setWeight and setAccessory return false when disconnected or invalid`() {
        val client = MobileCompanionClient()
        try {
            assertFalse(client.setWeight(85.0, "standard", 0))
            assertFalse(client.setWeight(Double.NaN, "standard", 0))
            assertFalse(client.setAccessory("INVALID_ACC"))
            assertFalse(client.setAccessory("BAR"))
            assertFalse(client.switchUser(""))
        } finally {
            client.close()
        }
    }

    @Test
    fun `MobileDiscoveredKiosk formats IPv4 and bracketed IPv6 URLs safely`() {
        assertEquals(
            "http://192.168.1.50:53013",
            MobileDiscoveredKiosk("Swonal-Tonal", "192.168.1.50", 53013).baseUrl
        )
        assertEquals(
            "http://[fe80::1]:53013",
            MobileDiscoveredKiosk("Swonal-Tonal", "fe80::1%wlan0", 53013).baseUrl
        )
    }
}
