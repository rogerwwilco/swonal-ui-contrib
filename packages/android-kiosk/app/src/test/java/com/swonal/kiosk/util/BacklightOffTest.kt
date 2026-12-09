package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BacklightOffTest {

    private val led = BacklightOffPolicy.LED_BACKLIGHT

    /** An in-memory backlight node behind a fake root shell. */
    private class FakeIo(
        var nodes: MutableMap<String, Int> = mutableMapOf(BacklightOffPolicy.LED_BACKLIGHT to 255),
        var max: Int? = 255
    ) : BacklightIo {
        var rootWorks = true
        var directWorks = false
        /** A driver with a floor: writing 0 leaves this value instead. */
        var floor: Int? = null
        /** The zero write's `su` times out (returns null); [writeBeforeTimeout] says whether 0 was written. */
        var writeTimesOut = false
        var writeBeforeTimeout = true
        /** The node can't be read back after writing 0. */
        var afterUnreadable = false
        /** Restore commands fail (null), or run but the driver keeps the node at 0. */
        var restoreFails = false
        var restoreIgnored = false
        val calls = mutableListOf<String>()

        override fun listNodes(): List<BacklightNode>? {
            calls += "list"
            if (!rootWorks) return null
            return nodes.map { (path, value) -> BacklightNode(path, value, max) }
        }

        override fun writeZero(path: String): BacklightWrite? {
            calls += "zero"
            if (!rootWorks) return null
            if (writeTimesOut) {
                if (writeBeforeTimeout && path in nodes) nodes[path] = 0
                return null
            }
            val before = nodes[path] ?: return BacklightWrite(null, null)
            nodes[path] = floor ?: 0
            return BacklightWrite(before, if (afterUnreadable) null else nodes[path])
        }

        override fun restoreIfZero(path: String, value: Int): Int? {
            calls += "restore:$value"
            if (!rootWorks || restoreFails) return null
            if (nodes[path] == 0 && !restoreIgnored) nodes[path] = value
            return nodes[path]
        }

        override fun readDirect(path: String): Int? = if (directWorks) nodes[path] else null

        override fun listDirect(): List<BacklightNode> =
            if (directWorks) nodes.map { (path, value) -> BacklightNode(path, value, null) } else emptyList()

        /** Root calls; [readDirect] and [listDirect] aren't recorded. */
        val rootCalls: Int get() = calls.size
    }

    private class FakeStore(var value: Int? = null) : BacklightRestoreStore {
        var saveWorks = true
        override fun load(): Int? = value
        override fun save(value: Int?): Boolean {
            if (!saveWorks) return false
            this.value = value
            return true
        }
    }

    private val logs = mutableListOf<String>()

    private fun blanker(io: FakeIo, store: FakeStore = FakeStore()) = BacklightOff(io, store) { logs += it }

    // --- node selection ---------------------------------------------------------------------

    @Test
    fun `prefers the LED backlight, else the first backlight-class node, else none`() {
        val bl = BacklightNode("/sys/class/backlight/panel0/brightness", 100, 255)
        val bl2 = BacklightNode("/sys/class/backlight/panel1/brightness", 100, 255)
        val ledNode = BacklightNode(led, 10, 255)
        assertEquals(ledNode, BacklightOffPolicy.selectNode(listOf(bl, ledNode)))
        assertEquals(bl, BacklightOffPolicy.selectNode(listOf(bl, bl2)))
        assertNull(BacklightOffPolicy.selectNode(emptyList()))
    }

    @Test
    fun `skips unreadable nodes and anything that isn't a backlight brightness file`() {
        val unreadableLed = BacklightNode(led, null, 255)
        val bl = BacklightNode("/sys/class/backlight/panel0/brightness", 80, 100)
        assertEquals(bl, BacklightOffPolicy.selectNode(listOf(unreadableLed, bl)))
        // An unexpanded glob (no backlight-class devices) or other paths never match.
        assertNull(BacklightOffPolicy.selectNode(listOf(BacklightNode(BacklightOffPolicy.BACKLIGHT_CLASS_GLOB, 1, 1))))
        assertNull(BacklightOffPolicy.selectNode(listOf(BacklightNode("/sys/class/leds/red/brightness", 1, 255))))
    }

    // --- restore value ----------------------------------------------------------------------

    @Test
    fun `restores the value read before sleeping, or max_brightness when it was 0 or unreadable`() {
        assertEquals(10, BacklightOffPolicy.restoreValue(10, 255))
        assertEquals(255, BacklightOffPolicy.restoreValue(0, 255))
        assertEquals(255, BacklightOffPolicy.restoreValue(null, 255))
        assertEquals(100, BacklightOffPolicy.restoreValue(300, 100))
        assertEquals(BacklightOffPolicy.DEFAULT_MAX_BRIGHTNESS, BacklightOffPolicy.restoreValue(null, null))
        assertEquals(BacklightOffPolicy.DEFAULT_MAX_BRIGHTNESS, BacklightOffPolicy.restoreValue(0, 0))
    }

    // --- turn off and restore ---------------------------------------------------------------

    @Test
    fun `turns the backlight off and restores the old value on wake`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore()
        val b = blanker(io, store)

        assertTrue(b.turnOff())
        assertEquals(0, io.nodes[led])
        assertEquals(10, store.value, "restore value kept on disk while dark")

        assertTrue(b.restore())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
        assertFalse(b.isHoldingOff)
    }

    @Test
    fun `restore never overrides a value Android wrote in the meantime`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        assertTrue(b.turnOff())
        io.nodes[led] = 255 // Android re-applied its own brightness
        assertTrue(b.restore())
        assertEquals(255, io.nodes[led])
    }

    @Test
    fun `restore does nothing when the backlight was never turned off`() {
        val io = FakeIo()
        assertFalse(blanker(io).restore())
        assertTrue(io.calls.isEmpty())
    }

    @Test
    fun `finds the node once per process`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        repeat(3) {
            b.turnOff()
            b.restore()
        }
        assertEquals(1, io.calls.count { it == "list" })
    }

    // --- fallback ---------------------------------------------------------------------------

    @Test
    fun `no root falls back to the dimmed screen and logs once`() {
        val io = FakeIo().apply { rootWorks = false }
        val b = blanker(io)
        assertFalse(b.turnOff())
        assertFalse(b.unavailable, "one failure may be a slow su")
        assertFalse(b.turnOff())
        assertTrue(b.unavailable)
        val callsWhenGivenUp = io.rootCalls
        assertFalse(b.turnOff())
        assertEquals(callsWhenGivenUp, io.rootCalls, "no more su once given up")
        assertEquals(2, logs.size, "one line for the failure, one for giving up")
    }

    @Test
    fun `no backlight node skips the feature for the process`() {
        val io = FakeIo(mutableMapOf())
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertTrue(b.unavailable)
        assertNull(store.value)
        assertFalse(b.turnOff())
        assertEquals(1, io.rootCalls)
        assertEquals(1, logs.size)
    }

    @Test
    fun `a driver that ignores 0 falls back and isn't retried`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { floor = 10 }
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertTrue(b.unavailable)
        assertFalse(b.isHoldingOff)
        assertNull(store.value)
        assertEquals(10, io.nodes[led])
    }

    @Test
    fun `a failed restore keeps the marker so the next start retries`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore()
        val b = blanker(io, store)
        assertTrue(b.turnOff())
        io.rootWorks = false
        b.restore()
        assertEquals(10, store.value)
    }

    // --- re-assert while asleep -------------------------------------------------------------

    @Test
    fun `re-asserts 0 only while still asleep`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        assertTrue(b.turnOff())

        io.nodes[led] = 10 // Android rewrote it
        assertTrue(b.recheck(stillAsleep = true))
        assertEquals(0, io.nodes[led])

        io.nodes[led] = 10
        assertFalse(b.recheck(stillAsleep = false))
        assertEquals(10, io.nodes[led])

        b.restore()
        io.nodes[led] = 10
        assertFalse(b.recheck(stillAsleep = true), "not holding the backlight any more")
        assertEquals(10, io.nodes[led])
    }

    @Test
    fun `with a readable node, a check that finds 0 needs no root`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { directWorks = true }
        val b = blanker(io)
        assertTrue(b.turnOff())
        val before = io.rootCalls
        assertFalse(b.recheck(stillAsleep = true))
        assertEquals(before, io.rootCalls)
        assertEquals(true, b.directReadable)
    }

    @Test
    fun `re-check backs off when only root can read the node`() {
        val direct = (0..10).map { BacklightOffPolicy.recheckDelayMs(it, directReadable = true) }.toSet()
        assertEquals(setOf(BacklightOffPolicy.DIRECT_RECHECK_MS), direct)
        val root = (0..10).map { BacklightOffPolicy.recheckDelayMs(it, directReadable = false) }
        assertEquals(root.sorted(), root, "never speeds up")
        assertEquals(300_000L, root.last())
        assertEquals(root, (0..10).map { BacklightOffPolicy.recheckDelayMs(it, directReadable = null) })
    }

    // --- the awake watchdog: restore on start --------------------------------------------------

    private fun BacklightOff.watchAwake(enabled: Boolean = true) = watch(asleep = false, featureEnabled = enabled)

    @Test
    fun `on start, restores a backlight a killed kiosk left at 0`() {
        val io = FakeIo(mutableMapOf(led to 0))
        val store = FakeStore(10) // written by the previous process before it went dark
        val b = blanker(io, store)
        assertEquals(WatchResult.RESTORED, b.watchAwake())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
    }

    @Test
    fun `on start, a leftover marker with a lit screen just clears the marker`() {
        val io = FakeIo(mutableMapOf(led to 255))
        val store = FakeStore(10)
        blanker(io, store).watchAwake()
        assertEquals(255, io.nodes[led])
        assertNull(store.value)

        // Readable without root: cleared with no root call at all.
        val direct = FakeIo(mutableMapOf(led to 255)).apply { directWorks = true }
        val store2 = FakeStore(10)
        assertEquals(WatchResult.LIT, blanker(direct, store2).watchAwake())
        assertNull(store2.value)
        assertEquals(0, direct.rootCalls)
    }

    @Test
    fun `on start, nothing pending means no root call`() {
        val io = FakeIo(mutableMapOf(led to 255))
        assertEquals(WatchResult.CANT_READ, blanker(io).watchAwake(), "unreadable and nothing owed: stop")
        assertTrue(io.calls.isEmpty())
        val direct = FakeIo(mutableMapOf(led to 255)).apply { directWorks = true }
        assertEquals(WatchResult.LIT, blanker(direct).watchAwake())
        assertTrue(direct.calls.isEmpty())
    }

    @Test
    fun `on start, a dark node seen without root is restored to max even without a marker`() {
        val io = FakeIo(mutableMapOf(led to 0)).apply { directWorks = true }
        val store = FakeStore()
        assertEquals(WatchResult.RESTORED, blanker(io, store).watchAwake())
        assertEquals(255, io.nodes[led])
    }

    @Test
    fun `with the setting off, a dark node with nothing owed is left alone`() {
        val io = FakeIo(mutableMapOf(led to 0)).apply { directWorks = true }
        assertEquals(WatchResult.LIT, blanker(io).watchAwake(enabled = false))
        assertEquals(0, io.nodes[led])
        assertTrue(io.calls.isEmpty())
    }

    @Test
    fun `never restores while asleep`() {
        val io = FakeIo(mutableMapOf(led to 0)).apply { directWorks = true }
        val store = FakeStore(10)
        blanker(io, store).watch(asleep = true, featureEnabled = true)
        assertEquals(0, io.nodes[led])
        assertEquals(10, store.value)
        assertTrue(io.calls.isEmpty())
    }

    @Test
    fun `awake but still holding the backlight off restores it`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val b = blanker(io)
        assertTrue(b.turnOff())
        assertEquals(WatchResult.RESTORED, b.watchAwake())
        assertEquals(10, io.nodes[led])
        assertFalse(b.isHoldingOff)
    }

    @Test
    fun `restores to the last level it saw when nothing is owed`() {
        val io = FakeIo(mutableMapOf(led to 120)).apply { directWorks = true }
        val b = blanker(io)
        assertEquals(WatchResult.LIT, b.watchAwake())
        io.nodes[led] = 0 // a late zero write, after the marker was cleared
        assertEquals(WatchResult.RESTORED, b.watchAwake())
        assertEquals(120, io.nodes[led])
    }

    // --- unknown outcomes keep the recovery state (review round 1) --------------------------

    @Test
    fun `a restore value that can't be saved keeps the dimmed screen`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore().apply { saveWorks = false }
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertFalse("zero" in io.calls, "never goes dark without the marker on disk")
        assertEquals(10, io.nodes[led])
        assertNull(b.restoreValue)
    }

    @Test
    fun `a timed-out zero write keeps the marker and the restore value, and wake restores`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { writeTimesOut = true }
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertEquals(0, io.nodes[led], "the write ran before the timeout")
        assertEquals(10, store.value)
        assertEquals(10, b.restoreValue)
        assertFalse(b.isHoldingOff, "not confirmed, so no re-checks while asleep")

        assertTrue(b.restore())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
        assertNull(b.restoreValue)
    }

    @Test
    fun `a timed-out zero write that never ran leaves a lit screen alone and clears on wake`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply {
            writeTimesOut = true
            writeBeforeTimeout = false
        }
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertEquals(10, store.value)
        assertTrue(b.restore())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
    }

    @Test
    fun `an unreadable read-back with a failed rollback keeps the marker for the next start`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply {
            afterUnreadable = true
            restoreFails = true
        }
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertTrue(b.unavailable)
        assertEquals(10, store.value)
        assertEquals(10, b.restoreValue)

        io.restoreFails = false
        assertEquals(WatchResult.RESTORED, b.watchAwake())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
        assertNull(b.restoreValue)
    }

    @Test
    fun `an unreadable read-back with a rollback that reads on clears the marker`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { afterUnreadable = true }
        val store = FakeStore()
        val b = blanker(io, store)
        assertFalse(b.turnOff())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
        assertNull(b.restoreValue)
    }

    @Test
    fun `a restore that reads back 0 keeps the marker, and the watchdog retries`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore()
        val b = blanker(io, store)
        assertTrue(b.turnOff())
        io.restoreIgnored = true
        assertTrue(b.restore())
        assertEquals(0, io.nodes[led])
        assertEquals(10, store.value, "0 isn't a confirmed restore")
        assertEquals(10, b.restoreValue)

        io.restoreIgnored = false
        assertEquals(WatchResult.RESTORED, b.watchAwake())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
        assertNull(b.restoreValue)
    }

    @Test
    fun `on start, a restore that reads back 0 keeps the marker`() {
        val io = FakeIo(mutableMapOf(led to 0)).apply { restoreIgnored = true }
        val store = FakeStore(10)
        assertEquals(WatchResult.DARK, blanker(io, store).watchAwake())
        assertEquals(10, store.value)
    }

    @Test
    fun `on start, a failed node lookup keeps the marker, a confirmed missing node clears it`() {
        val failing = FakeIo(mutableMapOf(led to 0)).apply { rootWorks = false }
        val kept = FakeStore(10)
        val b = blanker(failing, kept)
        assertEquals(WatchResult.DARK, b.watchAwake())
        assertEquals(10, kept.value, "root timed out: try again")
        failing.rootWorks = true
        assertEquals(WatchResult.RESTORED, b.watchAwake(), "a later run retries")
        assertEquals(10, failing.nodes[led])
        assertNull(kept.value)

        val cleared = FakeStore(10)
        assertEquals(WatchResult.CANT_READ, blanker(FakeIo(mutableMapOf()), cleared).watchAwake())
        assertNull(cleared.value)
    }

    @Test
    fun `the watchdog keeps retrying a failed restore until the backlight reads on`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore()
        val b = blanker(io, store)
        assertTrue(b.turnOff())
        io.restoreFails = true
        assertTrue(b.restore())
        repeat(3) { assertEquals(WatchResult.DARK, b.watchAwake()) }
        assertEquals(0, io.nodes[led])
        assertEquals(10, store.value, "still owed while root keeps failing")
        assertEquals(10, b.restoreValue)

        io.restoreFails = false
        assertEquals(WatchResult.RESTORED, b.watchAwake())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
        assertNull(b.restoreValue, "confirmed: nothing owed")
        val calls = io.rootCalls
        assertEquals(WatchResult.CANT_READ, b.watchAwake(), "unreadable and nothing owed: no root call")
        assertEquals(calls, io.rootCalls)
    }

    @Test
    fun `a watchdog read that finds the node lit without root confirms the restore`() {
        val io = FakeIo(mutableMapOf(led to 10)).apply { directWorks = true }
        val store = FakeStore()
        val b = blanker(io, store)
        assertTrue(b.turnOff())
        io.restoreFails = true
        b.restore()
        io.nodes[led] = 255 // Android re-applied its brightness when the overlay went away
        val calls = io.rootCalls
        assertEquals(WatchResult.LIT, b.watchAwake())
        assertEquals(calls, io.rootCalls, "no root call")
        assertNull(store.value)
        assertNull(b.restoreValue)
    }

    @Test
    fun `a wake restores when this sleep may have darkened the screen or an earlier restore is still owed`() {
        assertTrue(BacklightOffPolicy.restoreOnWake(armed = true, restoreOwed = false))
        assertTrue(BacklightOffPolicy.restoreOnWake(armed = false, restoreOwed = true), "a sleep with the setting off doesn't drop it")
        assertFalse(BacklightOffPolicy.restoreOnWake(armed = false, restoreOwed = false))
    }

    @Test
    fun `an owed restore carries over to the next sleep and its wake`() {
        val io = FakeIo(mutableMapOf(led to 10))
        val store = FakeStore()
        val b = blanker(io, store)
        assertTrue(b.turnOff())
        io.restoreFails = true
        b.restore() // fails: still owed
        // Next sleep (setting on): the restore value carries over, the node is turned off again.
        io.restoreFails = false
        assertTrue(b.turnOff())
        assertEquals(10, b.restoreValue)
        assertTrue(b.restore())
        assertEquals(10, io.nodes[led])
        assertNull(store.value)
    }

    @Test
    fun `the watchdog reads fast after a wake, then slowly, and backs off root calls`() {
        fun delay(r: WatchResult, direct: Boolean, streak: Int = 0, owed: Boolean = false, soon: Boolean = false, fg: Boolean = true) =
            BacklightOffPolicy.watchDelayMs(r, direct, streak, owed, soon, fg)
        // Readable without root: fast while owed or soon after a wake/start, then slow in the foreground.
        assertEquals(BacklightOffPolicy.WATCH_FAST_MS, delay(WatchResult.LIT, true, soon = true))
        assertEquals(BacklightOffPolicy.WATCH_FAST_MS, delay(WatchResult.LIT, true, owed = true))
        assertEquals(BacklightOffPolicy.WATCH_SLOW_MS, delay(WatchResult.LIT, true))
        assertNull(delay(WatchResult.LIT, true, fg = false), "no host in the foreground: stop")
        assertTrue(BacklightOffPolicy.WATCH_FAST_MS <= 5_000L)
        assertTrue(BacklightOffPolicy.WATCH_SOON_MS >= 30_000L)
        // A failed restore backs off.
        val dark = (1..10).map { delay(WatchResult.DARK, true, streak = it)!! }
        assertEquals(dark.sorted(), dark, "never speeds up")
        assertEquals(300_000L, dark.last())
        // Only root can read: root checks only while a restore is owed, with backoff.
        assertEquals(BacklightOffPolicy.ROOT_BACKOFF_MS[0], delay(WatchResult.RESTORED, false, streak = 1, owed = true))
        assertNull(delay(WatchResult.RESTORED, false, streak = 1, soon = true))
        assertNull(delay(WatchResult.CANT_READ, false, soon = true))
    }

    @Test
    fun `a zero write can't land after its su times out`() {
        assertTrue(BacklightOffPolicy.ZERO_WRITE_DEADLINE_MS < BacklightOffPolicy.ROOT_TIMEOUT_MS)
        assertTrue(BacklightOffPolicy.ZERO_WRITE_DEADLINE_MS >= 500L, "room for a normal su start")
    }
}
