package com.swonal.wear.health

import android.Manifest
import com.swonal.wear.net.DiscoveredKiosk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WearPermissionsTest {

    @Test
    fun `API 35 (Wear OS 5) requests BODY_SENSORS, ACTIVITY_RECOGNITION, and POST_NOTIFICATIONS`() {
        val perms = WearPermissions.requiredPermissions(sdkInt = 35, targetSdk = 35)
        assertTrue(Manifest.permission.BODY_SENSORS in perms)
        assertFalse(WearPermissions.READ_HEART_RATE in perms)
        assertTrue(Manifest.permission.ACTIVITY_RECOGNITION in perms)
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in perms)
    }

    @Test
    fun `API 36 with targetSdk 35 stays in BODY_SENSORS compatibility mode`() {
        val perms = WearPermissions.requiredPermissions(sdkInt = 36, targetSdk = 35)
        assertTrue(Manifest.permission.BODY_SENSORS in perms)
        assertFalse(WearPermissions.READ_HEART_RATE in perms)
    }

    @Test
    fun `API 36 with targetSdk 36 requests READ_HEART_RATE instead of BODY_SENSORS`() {
        val perms = WearPermissions.requiredPermissions(sdkInt = 36, targetSdk = 36)
        assertTrue(WearPermissions.READ_HEART_RATE in perms)
        assertFalse(Manifest.permission.BODY_SENSORS in perms)
        assertTrue(Manifest.permission.ACTIVITY_RECOGNITION in perms)
        assertTrue(Manifest.permission.POST_NOTIFICATIONS in perms)
    }

    @Test
    fun `DiscoveredKiosk formats IPv4 and bracketed IPv6 URLs safely`() {
        assertEquals(
            "http://192.168.1.42:53013",
            DiscoveredKiosk("Swonal", "192.168.1.42", 53013).baseUrl
        )
        assertEquals(
            "http://[fe80::1]:53013",
            DiscoveredKiosk("Swonal", "fe80::1%wlan0", 53013).baseUrl
        )
    }
}
