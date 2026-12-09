package com.swonal.wear.companion.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.net.InetAddress

class MobileNsdDiscoveryTest {

    @Test
    fun `selectPreferredAddress prefers IPv4 over IPv6 and rejects link-local IPv6`() {
        val linkLocalV6 = InetAddress.getByName("fe80::1234:5678:9abc:def0")
        val globalV6 = InetAddress.getByName("2001:db8::1")
        val lanV4 = InetAddress.getByName("192.168.1.42")

        val selected = MobileNsdDiscovery.selectPreferredAddress(listOf(linkLocalV6, globalV6, lanV4))
        assertEquals("192.168.1.42", selected?.hostAddress)
    }

    @Test
    fun `selectPreferredAddress rejects link-local IPv6 and loopback when no reachable address exists`() {
        val linkLocalV6 = InetAddress.getByName("fe80::1")
        val loopbackV4 = InetAddress.getByName("127.0.0.1")
        val loopbackV6 = InetAddress.getByName("::1")

        assertNull(MobileNsdDiscovery.selectPreferredAddress(listOf(linkLocalV6, loopbackV4, loopbackV6)))
    }

    @Test
    fun `selectPreferredAddress falls back to non-link-local IPv6 when no IPv4 is present`() {
        val linkLocalV6 = InetAddress.getByName("fe80::1")
        val ulaV6 = InetAddress.getByName("fd00::42")

        val selected = MobileNsdDiscovery.selectPreferredAddress(listOf(linkLocalV6, ulaV6))
        assertEquals(ulaV6.hostAddress, selected?.hostAddress)
    }
}
