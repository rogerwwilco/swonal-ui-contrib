package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.PriorityQueue

/**
 * [BacklightCoordinator] on a virtual clock: the worker and the main looper are one time-ordered
 * queue. Main-thread calls that happen while a worker task is still running are made from inside
 * the fake root shell ([FakeIo.duringNextRootCall]), which is where the real worker would block.
 */
class BacklightCoordinatorTest {

    private val led = BacklightOffPolicy.LED_BACKLIGHT

    private class Loop {
        private class Task(val at: Long, val seq: Long, val run: () -> Unit)

        var now = 0L
            private set
        private var seq = 0L
        private val queue = PriorityQueue<Task>(compareBy<Task>({ it.at }, { it.seq }))

        val scheduler = BacklightCoordinator.Scheduler { delayMs, task -> queue += Task(now + delayMs, seq++, task) }

        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = queue.peek() ?: break
                if (next.at > end) break
                queue.poll()
                now = next.at
                next.run()
            }
            now = end
        }
    }

    /** One LED backlight node (the Tonal V1's), readable without root unless [directWorks] is off. */
    private class FakeIo(var value: Int = 200) : BacklightIo {
        var directWorks = true
        var restoreFailures = 0
        /** The zero write's `su` times out before the write runs; [landStalledWrite] runs it later. */
        var zeroWriteStalls = false
        private var stalled = false
        var duringNextRootCall: (() -> Unit)? = null
        val rootCalls = mutableListOf<String>()

        private fun root(name: String) {
            rootCalls += name
            duringNextRootCall?.let { duringNextRootCall = null; it() }
        }

        fun landStalledWrite() {
            check(stalled)
            stalled = false
            value = 0
        }

        override fun listNodes(): List<BacklightNode> {
            root("list")
            return listOf(BacklightNode(BacklightOffPolicy.LED_BACKLIGHT, value, 255))
        }

        override fun writeZero(path: String): BacklightWrite? {
            root("zero")
            if (zeroWriteStalls) {
                stalled = true
                return null
            }
            val before = value
            value = 0
            return BacklightWrite(before, 0)
        }

        override fun restoreIfZero(path: String, value: Int): Int? {
            root("restore")
            if (restoreFailures > 0) {
                restoreFailures--
                return null
            }
            if (this.value == 0) this.value = value
            return this.value
        }

        override fun readDirect(path: String): Int? = if (directWorks) value else null

        override fun listDirect(): List<BacklightNode> =
            if (directWorks) listOf(BacklightNode(BacklightOffPolicy.LED_BACKLIGHT, value, null)) else emptyList()

        val restores: Int get() = rootCalls.count { it == "restore" }
    }

    private class FakeStore(var value: Int? = null) : BacklightRestoreStore {
        override fun load(): Int? = value
        override fun save(value: Int?): Boolean {
            this.value = value
            return true
        }
    }

    private val loop = Loop()
    private var displayOn = true

    private fun coordinator(io: FakeIo, store: FakeStore = FakeStore()) = BacklightCoordinator(
        backlight = BacklightOff(io, store) {},
        worker = loop.scheduler,
        main = loop.scheduler,
        clock = { loop.now },
        displayOn = { displayOn },
        log = { _, _ -> }
    )

    /** Sleeps until the backlight is off (the overlay's settle time). */
    private fun BacklightCoordinator.sleepAndSettle() {
        sleep(enabled = true)
        loop.advance(BacklightOffPolicy.SETTLE_MS)
    }

    @Test
    fun `a normal sleep goes dark and wake restores before the overlay goes`() {
        val io = FakeIo()
        val c = coordinator(io)
        c.started(enabled = true)
        c.sleepAndSettle()
        assertEquals(0, io.value)

        var dismissed = false
        c.wake { dismissed = true }
        assertEquals(false, dismissed, "the overlay waits for the restore")
        loop.advance(0)
        assertEquals(200, io.value)
        assertTrue(dismissed)
    }

    @Test
    fun `a zero write that lands after a wake's restore cleared the marker is undone within the fast interval`() {
        val io = FakeIo()
        val store = FakeStore()
        val c = coordinator(io, store)
        c.started(enabled = true)
        io.zeroWriteStalls = true // the root shell passed its clock check, then stalled before writing
        c.sleepAndSettle()
        assertEquals(200, store.value, "an unknown outcome keeps the marker")

        c.wake {}
        loop.advance(1_000)
        assertNull(store.value, "the restore read the node lit and cleared the marker")

        io.landStalledWrite()
        assertEquals(0, io.value)
        loop.advance(BacklightOffPolicy.WATCH_FAST_MS)
        assertEquals(200, io.value)
    }

    @Test
    fun `a zero write that lands after a restart's recovery is undone, soon after the start or later`() {
        val store = FakeStore()
        val io = FakeIo()
        val before = coordinator(io, store)
        before.started(enabled = true)
        io.zeroWriteStalls = true
        before.sleepAndSettle()
        assertEquals(200, store.value)
        // The kiosk is killed while asleep; a new process starts with the old write still in flight.
        val after = coordinator(io, store)
        after.started(enabled = true)
        loop.advance(0)
        assertNull(store.value, "the new process read the node lit and cleared the marker")
        assertEquals(0, io.restores, "with no root call")

        io.landStalledWrite()
        loop.advance(BacklightOffPolicy.WATCH_FAST_MS)
        assertEquals(200, io.value, "restored to the last level seen")

        // Long after the start: the slow reads still catch it.
        loop.advance(BacklightOffPolicy.WATCH_SOON_MS)
        io.value = 0
        loop.advance(BacklightOffPolicy.WATCH_SLOW_MS)
        assertEquals(200, io.value)
    }

    @Test
    fun `an earlier turn-off racing an unarmed wake ends with the backlight restored`() {
        for (direct in listOf(true, false)) {
            val io = FakeIo().apply { directWorks = direct }
            val c = coordinator(io)
            c.started(enabled = true)
            // While the turn-off is still listing the node: wake (armed), sleep with the setting
            // off, wake again (unarmed, and nothing is owed yet). The first wake's restore fails.
            io.restoreFailures = 1
            io.duringNextRootCall = {
                c.wake {}
                c.sleep(enabled = false)
                c.wake {}
            }
            c.sleep(enabled = true)
            loop.advance(BacklightOffPolicy.SETTLE_MS)
            loop.advance(BacklightOffPolicy.WATCH_FAST_MS)
            assertEquals(200, io.value, "direct read: $direct")
        }
    }

    @Test
    fun `the watchdog makes no root call while the node reads on`() {
        val io = FakeIo()
        val c = coordinator(io)
        c.started(enabled = true)
        loop.advance(10 * 60_000L)
        c.sleepAndSettle()
        c.wake {}
        loop.advance(10 * 60_000L)
        assertEquals(listOf("list", "zero", "restore"), io.rootCalls, "only the sleep's own turn-off and restore")
    }

    @Test
    fun `the watchdog never runs while asleep`() {
        val io = FakeIo()
        val c = coordinator(io)
        c.started(enabled = true)
        c.sleepAndSettle()
        loop.advance(10 * 60_000L)
        assertEquals(0, io.value, "still dark while asleep")
        assertEquals(0, io.restores)

        c.wake {}
        loop.advance(0)
        assertEquals(200, io.value)
    }

    @Test
    fun `the watchdog leaves a display that is off alone`() {
        val io = FakeIo(value = 0)
        val c = coordinator(io, FakeStore(200))
        displayOn = false
        c.started(enabled = true)
        loop.advance(5 * 60_000L)
        assertEquals(0, io.value)
        assertEquals(0, io.restores)
        displayOn = true
        loop.advance(BacklightOffPolicy.WATCH_SLOW_MS)
        assertEquals(200, io.value)
    }

    @Test
    fun `with no host in the foreground, the watchdog stops after its fast reads`() {
        val io = FakeIo()
        val c = coordinator(io)
        c.started(enabled = true)
        c.stopped()
        loop.advance(BacklightOffPolicy.WATCH_SOON_MS + BacklightOffPolicy.WATCH_FAST_MS)
        io.value = 0
        loop.advance(10 * 60_000L)
        assertEquals(0, io.value)
        assertEquals(0, io.restores)
    }

    @Test
    fun `when only root can read the node, nothing owed means no root call`() {
        val io = FakeIo().apply { directWorks = false }
        val c = coordinator(io)
        c.started(enabled = true)
        loop.advance(10 * 60_000L)
        assertTrue(io.rootCalls.isEmpty())
    }
}
