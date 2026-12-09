package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RootBacklightIoTest {

    private fun ok(stdout: String) = BoundedShell.Result(0, stdout, "", timedOut = false)

    @Test
    fun `parses the node listing`() {
        val nodes = RootBacklightIo.parseListing(
            ok(
                "SWBL|/sys/class/leds/lcd-backlight/brightness|10|255\n" +
                    "SWBL|/sys/class/backlight/panel0/brightness||\n" +
                    "SWBL_END"
            )
        )
        assertEquals(
            listOf(
                BacklightNode("/sys/class/leds/lcd-backlight/brightness", 10, 255),
                BacklightNode("/sys/class/backlight/panel0/brightness", null, null)
            ),
            nodes
        )
        assertEquals(emptyList<BacklightNode>(), RootBacklightIo.parseListing(ok("SWBL_END")))
    }

    @Test
    fun `a failed, cut short or non-root listing is null, not empty`() {
        assertNull(RootBacklightIo.parseListing(BoundedShell.Result(1, "", "Permission denied", timedOut = false)))
        assertNull(RootBacklightIo.parseListing(BoundedShell.Result(-1, "SWBL_END", "", timedOut = true)))
        assertNull(RootBacklightIo.parseListing(ok("SWBL|/sys/class/leds/lcd-backlight/brightness|10|255")))
        assertNull(RootBacklightIo.parseListing(BoundedShell.Result(2, "SWBL_NOT_ROOT", "", timedOut = false)))
    }

    @Test
    fun `parses write and restore results`() {
        assertEquals(BacklightWrite(10, 0), RootBacklightIo.parseWrite(ok("SWBL|10|0")))
        assertEquals(BacklightWrite(null, null), RootBacklightIo.parseWrite(ok("SWBL||")))
        assertNull(RootBacklightIo.parseWrite(BoundedShell.Result(1, "SWBL|10|0", "", timedOut = false)))
        assertEquals(255, RootBacklightIo.parseRestore(ok("SWBL|255")))
        assertNull(RootBacklightIo.parseRestore(ok("")))
    }

    @Test
    fun `commands only take plain sysfs brightness paths and positive values`() {
        assertTrue(RootBacklightIo.isSafePath(BacklightOffPolicy.LED_BACKLIGHT))
        assertTrue(RootBacklightIo.isSafePath("/sys/class/backlight/panel-0.1/brightness"))
        assertFalse(RootBacklightIo.isSafePath("/sys/class/leds/x'; reboot; '/brightness"))
        assertFalse(RootBacklightIo.isSafePath("/sys/class/../../data/brightness"))
        assertFalse(RootBacklightIo.isSafePath("/data/local/tmp/brightness"))
        assertNull(RootBacklightIo.writeZeroCommand("/data/local/tmp/brightness", 1L))
        assertNull(RootBacklightIo.restoreCommand(BacklightOffPolicy.LED_BACKLIGHT, 0))
    }

    @Test
    fun `commands refuse to run unless root and list both candidate kinds`() {
        val list = RootBacklightIo.listCommand()
        assertTrue(list.startsWith("if [ \"\$(id -u)\" != \"0\" ]"))
        assertTrue(list.contains(BacklightOffPolicy.LED_BACKLIGHT))
        assertTrue(list.contains(BacklightOffPolicy.BACKLIGHT_CLASS_GLOB))
        val restore = RootBacklightIo.restoreCommand(BacklightOffPolicy.LED_BACKLIGHT, 10)!!
        assertTrue(restore.contains("= 0 ]; then echo 10 >"), "restore writes only when the node reads 0")
    }

    @Test
    fun `the zero write only writes before its deadline, on the uptime clock`() {
        val cmd = RootBacklightIo.writeZeroCommand(BacklightOffPolicy.LED_BACKLIGHT, 123_456L)!!
        assertTrue(cmd.contains("read u r < /proc/uptime; d=\${u#*.}; u=\${u%.*}\${d%?}; "))
        assertTrue(
            cmd.contains("if [ \"\$u\" -le 123456 ] 2>/dev/null; then echo 0 > \"\$f\"; "),
            "the check comes right before the write"
        )
        assertTrue(cmd.endsWith("else echo SWBL_LATE; exit 3; fi"), "late (or no clock): no write")
        assertNull(RootBacklightIo.parseWrite(BoundedShell.Result(3, "SWBL_LATE", "", timedOut = false)))
    }

    @Test
    fun `the deadline is sent with the command, from the same clock`() {
        val sent = mutableListOf<String>()
        val io = RootBacklightIo(
            su = { sent += it; ok("SWBL|10|0") },
            readFile = { "12345.67 54321.00\n" }
        )
        assertEquals(BacklightWrite(10, 0), io.writeZero(BacklightOffPolicy.LED_BACKLIGHT))
        val deadline = 123_456L + BacklightOffPolicy.ZERO_WRITE_DEADLINE_MS / 100
        assertTrue(sent.single().contains("-le $deadline ]"))

        // No readable clock: no zero write is sent at all.
        val noClock = RootBacklightIo(su = { sent += it; ok("SWBL|10|0") }, readFile = { "" })
        assertNull(noClock.writeZero(BacklightOffPolicy.LED_BACKLIGHT))
        assertEquals(1, sent.size)
    }

    @Test
    fun `parses uptime like the shell does`() {
        assertEquals(123_456L, RootBacklightIo.parseUptimeTenths("12345.67 54321.00\n"))
        assertEquals(0L, RootBacklightIo.parseUptimeTenths("0.05 0.00"))
        assertNull(RootBacklightIo.parseUptimeTenths("12345 1"))
        assertNull(RootBacklightIo.parseUptimeTenths(""))
    }

    @Test
    fun `io returns null when su fails and reads directly without root`() {
        val io = RootBacklightIo(
            su = { BoundedShell.Result(1, "", "denied", timedOut = false) },
            readFile = { if (it == "/proc/uptime") "100.00 1.00" else "  42\n" }
        )
        assertNull(io.listNodes())
        assertNull(io.writeZero(BacklightOffPolicy.LED_BACKLIGHT))
        assertNull(io.restoreIfZero(BacklightOffPolicy.LED_BACKLIGHT, 10))
        assertEquals(42, io.readDirect(BacklightOffPolicy.LED_BACKLIGHT))
        val denied = RootBacklightIo(readFile = { throw java.io.IOException("EACCES") })
        assertNull(denied.readDirect(BacklightOffPolicy.LED_BACKLIGHT))
    }

    @Test
    fun `lists the nodes it can read without root, LED backlight first, then backlight-class in name order`() {
        val files = mapOf(
            BacklightOffPolicy.LED_BACKLIGHT to "120\n",
            "/sys/class/backlight/panel1/brightness" to "7",
            "/sys/class/backlight/panel0/brightness" to "5"
        )
        val io = RootBacklightIo(
            su = { error("no root call") },
            readFile = { files[it] ?: throw java.io.IOException("EACCES") },
            listDir = { listOf("panel1", "panel0", "locked") }
        )
        assertEquals(
            listOf(
                BacklightNode(BacklightOffPolicy.LED_BACKLIGHT, 120, null),
                BacklightNode("/sys/class/backlight/panel0/brightness", 5, null),
                BacklightNode("/sys/class/backlight/panel1/brightness", 7, null)
            ),
            io.listDirect()
        )
        val none = RootBacklightIo(readFile = { throw java.io.IOException("EACCES") }, listDir = { null })
        assertEquals(emptyList<BacklightNode>(), none.listDirect())
    }
}
