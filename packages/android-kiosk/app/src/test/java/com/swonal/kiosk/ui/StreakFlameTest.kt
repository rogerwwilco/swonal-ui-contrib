package com.swonal.kiosk.ui

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.User
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.pow

/** The weekly streak flame on the active lifter's pill. */
@OptIn(ExperimentalCoroutinesApi::class)
class StreakFlameTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val ny = TimeZone.getTimeZone("America/New_York")
    private val minuteMs = 60_000L
    private val hourMs = 60 * minuteMs
    private val dayMs = 24 * hourMs

    /** 2026-12-04T15:00:00Z, a Friday. */
    private val t0 = 1_796_396_400_000L

    private fun key(user: String, sets: Long = 0, day: Int = 20261204) = StreakFlame.Key(user, null, sets, day, "UTC")

    private fun tick(day: Int, tzId: String = "UTC") = StreakFlame.DayTick(day, tzId)

    // --- Key, label, colors -------------------------------------------------------------------

    @Test
    fun `no key while the switch is off or nobody is active`() {
        val alex = User(id = "alex", name = "Alex", weekStart = Calendar.MONDAY)
        assertNull(StreakFlame.keyOf(alex, 3, tick(20261204), enabled = false))
        assertNull(StreakFlame.keyOf(null, 3, tick(20261204), enabled = true))
        assertEquals(
            StreakFlame.Key("alex", Calendar.MONDAY, 3, 20261204, "America/New_York"),
            StreakFlame.keyOf(alex, 3, tick(20261204, "America/New_York"), enabled = true)
        )
    }

    @Test
    fun `a new read only for the lifter, their week start, a logged set, a new day or zone, or a switch flip`() = runTest(UnconfinedTestDispatcher()) {
        val alex = User(id = "alex", name = "Alex", weekStart = Calendar.MONDAY)
        val lifter = MutableStateFlow<User?>(alex)
        val sets = MutableStateFlow(0L)
        val days = MutableSharedFlow<StreakFlame.DayTick>(replay = 1).apply { tryEmit(tick(20261204)) }
        val enabled = MutableSharedFlow<Boolean>(replay = 1).apply { tryEmit(true) }
        val keys = mutableListOf<StreakFlame.Key?>()
        val job = launch { StreakFlame.keys(lifter, sets, days, enabled).collect { keys += it } }

        lifter.value = alex.copy(name = "Alex B", accentColor = "#FF0000") // other profile edits: no read
        enabled.emit(true) // the switch re-read but not flipped: no read
        assertEquals(listOf<StreakFlame.Key?>(key("alex").copy(weekStart = Calendar.MONDAY)), keys)
        days.emit(tick(20261204)) // the hourly check, same day and zone: no read
        assertEquals(1, keys.size)

        lifter.value = alex.copy(weekStart = Calendar.SUNDAY)
        sets.value = 1
        days.emit(tick(20261205))
        days.emit(tick(20261205, "America/New_York")) // same date, new zone: a new read
        enabled.emit(false)
        lifter.value = User(id = "taylor", name = "Taylor") // ignored while off
        enabled.emit(true)
        assertEquals(
            listOf(
                StreakFlame.Key("alex", Calendar.MONDAY, 0, 20261204, "UTC"),
                StreakFlame.Key("alex", Calendar.SUNDAY, 0, 20261204, "UTC"),
                StreakFlame.Key("alex", Calendar.SUNDAY, 1, 20261204, "UTC"),
                StreakFlame.Key("alex", Calendar.SUNDAY, 1, 20261205, "UTC"),
                StreakFlame.Key("alex", Calendar.SUNDAY, 1, 20261205, "America/New_York"),
                null,
                StreakFlame.Key("taylor", null, 1, 20261205, "America/New_York")
            ),
            keys
        )
        job.cancel()
    }

    @Test
    fun `label is the number of weeks and the description reads as a streak`() {
        assertEquals("1", StreakFlame.label(1))
        assertEquals("12", StreakFlame.label(12))
        assertEquals("1-week streak", StreakFlame.description(1))
        assertEquals("12-week streak", StreakFlame.description(12))
    }

    private fun luminance(c: Int): Double {
        fun lin(v: Int): Double = (v / 255.0).let { s -> if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    }

    private fun contrast(a: Int, b: Int): Double {
        val (hi, lo) = luminance(a).let { la -> luminance(b).let { lb -> if (la > lb) la to lb else lb to la } }
        return (hi + 0.05) / (lo + 0.05)
    }

    /** [top] (with its alpha) over the opaque [bottom]. */
    private fun over(top: Int, bottom: Int): Int {
        val a = ((top ushr 24) and 0xFF) / 255.0
        fun ch(shift: Int) = (((top shr shift) and 0xFF) * a + ((bottom shr shift) and 0xFF) * (1 - a)).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** The active pill's background tint over the bar: the lifter's accent at this alpha (rebuildProfilePills). */
    private val activePillTint = 0.16f

    @Test
    fun `the flame keeps 3 to 1 contrast on the active pill in both themes`() {
        // The pills sit on the top bar (translucent surface over the canvas); orange, cyan, yellow and red accents.
        for (accent in listOf("#F97316", "#00F0FF", "#FACC15", "#EF4444")) {
            for (dark in listOf(false, true)) {
                val p = SwonalThemeTokens.resolve(if (dark) "dark" else "light", accent, systemNight = dark)
                for (bar in listOf(p.bgCanvas, over(p.bgSurfaceTop, p.bgCanvas), over(p.bgSurfaceBottom, p.bgCanvas))) {
                    val pill = over(ColorMath.withAlpha(ColorMath.parseHexColor(accent), activePillTint), bar)
                    val ratio = contrast(StreakFlame.flameColor(p), pill)
                    assertTrue(ratio >= 3.0, "accent $accent dark=$dark: $ratio")
                }
            }
        }
    }

    // --- Local midnight tick ------------------------------------------------------------------

    @Test
    fun `waits until the next local midnight, never more than an hour`() {
        // 23:30 UTC: 30 minutes to midnight.
        assertEquals(30 * minuteMs, StreakFlame.nextTickDelayMs(t0 + 8 * hourMs + 30 * minuteMs, utc))
        // 15:00 UTC: midnight is 9 h away; capped at an hour.
        assertEquals(hourMs, StreakFlame.nextTickDelayMs(t0, utc))
        // Local midnight, not UTC's: 23:30 in New York is 04:30 UTC (UTC midnight is 19.5 h away).
        assertEquals(30 * minuteMs, StreakFlame.nextTickDelayMs(t0 + 13 * hourMs + 30 * minuteMs, ny))
        // Half a second before midnight: at least a second, so it never spins.
        assertEquals(1_000L, StreakFlame.nextTickDelayMs(t0 + 9 * hourMs - 500, utc))
    }

    @Test
    fun `the wait lands on the new local day on clock-change nights`() {
        // Santiago moves its clocks forward at local midnight (Sun Sep 6 2026: midnight doesn't exist);
        // New York does at 02:00 (Sun Mar 8 2026). From 23:30 the evening before, the wait ends on the
        // new local day and not a moment earlier.
        val santiago = TimeZone.getTimeZone("America/Santiago")
        for ((tz, date) in listOf(santiago to Triple(2026, Calendar.SEPTEMBER, 5), ny to Triple(2026, Calendar.MARCH, 7))) {
            val now = Calendar.getInstance(tz).apply {
                clear()
                set(date.first, date.second, date.third, 23, 30)
            }.timeInMillis
            val wait = StreakFlame.nextTickDelayMs(now, tz)
            val today = HistoryCalendar.dayKey(now, tz)
            assertTrue(wait in 1_000L..hourMs, "${tz.id}: $wait")
            assertEquals(today, HistoryCalendar.dayKey(now + wait - 1, tz), tz.id)
            assertTrue(HistoryCalendar.dayKey(now + wait, tz) > today, tz.id)
        }
    }

    @Test
    fun `the day rolls over at local midnight, and a clock jump or zone change shows within the hour`() = runTest(UnconfinedTestDispatcher()) {
        var jump = 0L
        var zone = utc
        val start = t0 + 8 * hourMs + 30 * minuteMs // Fri Dec 4, 23:30 UTC
        val ticks = mutableListOf<StreakFlame.DayTick>()
        val job = launch {
            StreakFlame.dayTicks(now = { start + testScheduler.currentTime + jump }, zone = { zone }).collect { ticks += it }
        }
        assertEquals(listOf(tick(20261204)), ticks)
        advanceTimeBy(30 * minuteMs - 1)
        runCurrent()
        assertEquals(listOf(tick(20261204)), ticks)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(tick(20261204), tick(20261205)), ticks)

        // The wall clock jumps three days ahead (it was set by hand): picked up by the next hourly check.
        jump = 3 * dayMs
        advanceTimeBy(hourMs - 1)
        runCurrent()
        assertEquals(2, ticks.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(tick(20261208), ticks.last())

        // The kiosk moves to London (UTC+0 in December): same date, new zone, picked up within the hour.
        zone = TimeZone.getTimeZone("Europe/London")
        advanceTimeBy(hourMs)
        runCurrent()
        assertEquals(tick(20261208, "Europe/London"), ticks.last())
        // Later hourly checks on the same day and zone add nothing.
        advanceTimeBy(hourMs)
        runCurrent()
        assertEquals(listOf(tick(20261204), tick(20261205), tick(20261208), tick(20261208, "Europe/London")), ticks)
        job.cancel()
    }

    // --- Which pill ----------------------------------------------------------------------------

    @Test
    fun `finds the active lifter's pill with one pill per user or a single dropdown trigger`() {
        val two = listOf("a", "b")
        val three = listOf("a", "b", "c")
        assertEquals(1, StreakFlame.activePillIndex(2, two, "b"))
        assertEquals(0, StreakFlame.activePillIndex(1, listOf("a"), "a"))
        assertEquals(2, StreakFlame.activePillIndex(3, three, "c"))
        // More than two profiles grouped in a dropdown: the only pill is the trigger, the active lifter.
        assertEquals(0, StreakFlame.activePillIndex(1, three, "c"))
        assertNull(StreakFlame.activePillIndex(3, three, null))
        assertNull(StreakFlame.activePillIndex(2, two, "z"))
        // A layout it doesn't know: no flame rather than one on the wrong pill.
        assertNull(StreakFlame.activePillIndex(1, two, "b"))
        assertNull(StreakFlame.activePillIndex(0, emptyList(), "a"))
    }

    // --- Lookups ---------------------------------------------------------------------------------

    @Test
    fun `a lifter change clears the flame at once and a stale read never shows`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<StreakFlame.Key?>(key("alex"))
        val pending = mutableMapOf<String, CompletableDeferred<Int>>()
        val shown = mutableListOf<StreakFlame.Shown?>()
        val job = launch {
            StreakFlame.keyStreaks(keys) { k -> CompletableDeferred<Int>().also { pending[k.lifterId + k.setsLogged] = it }.await() }
                .collect { shown += it }
        }
        pending.getValue("alex0").complete(4)
        assertEquals(StreakFlame.Shown("alex", 4), shown.last())

        // Alex logs a set; Taylor's turn comes before the refresh returns.
        keys.value = key("alex", sets = 1)
        assertEquals(StreakFlame.Shown("alex", 4), shown.last())
        keys.value = key("taylor", sets = 1)
        assertNull(shown.last(), shown.toString())
        // Alex's late result is dropped; Taylor's shows.
        pending.getValue("alex1").complete(5)
        assertNull(shown.last(), shown.toString())
        pending.getValue("taylor1").complete(2)
        assertEquals(StreakFlame.Shown("taylor", 2), shown.last())
        assertTrue(shown.none { it == StreakFlame.Shown("alex", 5) }, shown.toString())
        job.cancel()
    }

    @Test
    fun `a stale read that can't be cancelled still never shows`() = runTest(UnconfinedTestDispatcher()) {
        // Like a SQLite read inside withDb: it finishes even after its key was replaced.
        val keys = MutableStateFlow<StreakFlame.Key?>(key("alex"))
        val alexRead = CompletableDeferred<Int>()
        val taylorRead = CompletableDeferred<Int>()
        val shown = mutableListOf<StreakFlame.Shown?>()
        val job = launch {
            StreakFlame.keyStreaks(keys) { k ->
                withContext(NonCancellable) { (if (k.lifterId == "alex") alexRead else taylorRead).await() }
            }.collect { shown += it }
        }
        try {
            keys.value = key("taylor")
            alexRead.complete(9)
            assertEquals(listOf<StreakFlame.Shown?>(null), shown)
            taylorRead.complete(2)
            assertEquals(listOf(null, StreakFlame.Shown("taylor", 2)), shown)
        } finally {
            // Reads that ignore cancellation must end, or a failing assertion would hang the test.
            alexRead.complete(0)
            taylorRead.complete(0)
            job.cancel()
        }
    }

    @Test
    fun `a restart keeps the flame already shown for the same lifter until the new value arrives`() = runTest(UnconfinedTestDispatcher()) {
        val read = CompletableDeferred<Int>()
        val shown = mutableListOf<StreakFlame.Shown?>()
        val job = launch {
            StreakFlame.keyStreaks(MutableStateFlow(key("alex", sets = 5)), initiallyShownFor = "alex") { read.await() }
                .collect { shown += it }
        }
        assertEquals(emptyList<StreakFlame.Shown?>(), shown) // no blink off while the read runs
        read.complete(4)
        assertEquals(listOf(StreakFlame.Shown("alex", 4)), shown)
        job.cancel()

        // Another lifter became active while stopped: the old flame goes at once.
        val other = mutableListOf<StreakFlame.Shown?>()
        val job2 = launch {
            StreakFlame.keyStreaks(MutableStateFlow(key("taylor")), initiallyShownFor = "alex") { CompletableDeferred<Int>().await() }
                .collect { other += it }
        }
        assertEquals(listOf<StreakFlame.Shown?>(null), other)
        job2.cancel()
    }

    @Test
    fun `a refresh for the same lifter keeps the flame until the new value arrives`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<StreakFlame.Key?>(key("alex"))
        val pending = mutableMapOf<StreakFlame.Key, CompletableDeferred<Int>>()
        val shown = mutableListOf<StreakFlame.Shown?>()
        val job = launch {
            StreakFlame.keyStreaks(keys) { k -> CompletableDeferred<Int>().also { pending[k] = it }.await() }
                .collect { shown += it }
        }
        pending.getValue(key("alex")).complete(1)
        // A new local day (the week may have ended): the flame stays until the new count is read.
        keys.value = key("alex", day = 20261207)
        assertEquals(StreakFlame.Shown("alex", 1), shown.last())
        pending.getValue(key("alex", day = 20261207)).complete(2)
        assertEquals(listOf(null, StreakFlame.Shown("alex", 1), StreakFlame.Shown("alex", 2)), shown)
        job.cancel()
    }

    @Test
    fun `the switch going off clears it, and no streak or a failed read shows nothing`() = runTest(UnconfinedTestDispatcher()) {
        val keys = MutableStateFlow<StreakFlame.Key?>(key("alex"))
        val results = ArrayDeque(listOf<() -> Int>({ 3 }, { 0 }, { error("db closed") }, { 6 }))
        val shown = mutableListOf<StreakFlame.Shown?>()
        val job = launch {
            StreakFlame.keyStreaks(keys) { results.removeFirst()() }.collect { shown += it }
        }
        assertEquals(StreakFlame.Shown("alex", 3), shown.last())
        keys.value = null // "Try new History" turned off
        assertNull(shown.last())
        keys.value = key("alex", sets = 1) // back on: 0 weeks
        assertNull(shown.last())
        keys.value = key("alex", sets = 2) // a failed read hides it (never a false number)
        assertNull(shown.last())
        keys.value = key("alex", sets = 3)
        assertEquals(StreakFlame.Shown("alex", 6), shown.last())
        assertEquals(listOf(null, StreakFlame.Shown("alex", 3), null, StreakFlame.Shown("alex", 6)), shown)
        job.cancel()
    }

    @Test
    fun `reads History's current weekly streak for the lifter, their week start and the key's zone`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val alex = db.createUser("Alex", weekStart = Calendar.MONDAY).id
            val taylor = db.createUser("Taylor", weekStart = Calendar.MONDAY).id
            val sam = db.createUser("Sam", weekStart = Calendar.MONDAY).id
            val riley = db.createUser("Riley", weekStart = Calendar.MONDAY).id
            val press = db.createExercise("Flame Press", "Chest").id
            suspend fun exec(sql: String) = db.withDb { it.execSQL(sql) }
            suspend fun workout(id: String, lifter: String, startedAt: String) {
                exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('$id', '$lifter', '$startedAt', 0)")
                exec(
                    "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                        "VALUES ('s-$id', '$id', '$press', 1, 100, 10, 1000, '$startedAt', 0, '$lifter')"
                )
            }
            // Alex: this week (Fri Dec 4) and the two Fridays before; one start stored with an offset.
            workout("a0", alex, IsoTime.formatUtc(t0))
            workout("a1", alex, IsoTime.formatUtc(t0 - 7 * dayMs))
            workout("a2", alex, "2026-11-20T10:00:00-05:00")
            // Taylor: Sun Nov 29 and Mon Nov 30 (New York). Monday weeks: two weeks; Sunday weeks: one.
            workout("t0", taylor, "2026-11-29T15:00:00.000Z")
            workout("t1", taylor, "2026-11-30T10:00:00-05:00")
            // Sam: one workout three weeks ago; the run is over (longest 1, current 0).
            workout("s0", sam, IsoTime.formatUtc(t0 - 21 * dayMs))
            // Riley: Wed Nov 25 and Mon Nov 30 01:00Z, which is still Sunday Nov 29 in New York.
            workout("r0", riley, "2026-11-25T15:00:00.000Z")
            workout("r1", riley, "2026-11-30T01:00:00.000Z")

            assertEquals(3, StreakFlame.currentWeeks(db, alex, Calendar.MONDAY, t0, ny))
            assertEquals(2, StreakFlame.currentWeeks(db, taylor, Calendar.MONDAY, t0, ny))
            assertEquals(1, StreakFlame.currentWeeks(db, taylor, Calendar.SUNDAY, t0, ny))
            assertEquals(0, StreakFlame.currentWeeks(db, sam, Calendar.MONDAY, t0, ny))
            // A key reads in its own zone: Monday weeks, UTC → this week and last (2); New York → last week only (1).
            assertEquals(2, StreakFlame.read(db, StreakFlame.Key(riley, Calendar.MONDAY, 0, 20261204, "UTC"), t0))
            assertEquals(1, StreakFlame.read(db, StreakFlame.Key(riley, Calendar.MONDAY, 0, 20261204, "America/New_York"), t0))
        } finally {
            db.close()
        }
    }

    // --- Placement in MainActivity (kept clear of areas open upstream PRs edit) ------------------

    private val main by lazy { File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText() }
    private val flame by lazy { File("src/main/java/com/swonal/kiosk/ui/StreakFlame.kt").readText() }

    @Test
    fun `MainActivity adds the flame right after the pills are rebuilt, never inside the pill builder`() {
        assertTrue(
            Regex("""if \(usersKey != lastUsersKey\) \{\s*lastUsersKey = usersKey\s*rebuildProfilePills\(ui\)\s*StreakFlame\.onPillsRebuilt\(binding\.profilePillsContainer, ui, currentPalette\)\s*}""")
                .containsMatchIn(main),
            "StreakFlame.onPillsRebuilt must follow rebuildProfilePills(ui) inside the usersKey check"
        )
        val builder = main.substringAfter("private fun rebuildProfilePills(").substringBefore("\n    private fun applyPaletteToAllViews(")
        assertTrue("StreakFlame" !in builder, "the flame must never be built inside rebuildProfilePills")
        assertEquals(1, Regex("""StreakFlame\.onPillsRebuilt\(""").findAll(main).count())
    }

    @Test
    fun `MainActivity collects the flame after Auto-Complete in the STARTED block, away from the Last time collector`() {
        val observe = main.substringAfter("private fun observeStateFlows()").substringBefore("\n    private fun resetHotPathCaches()")
        val lastTime = observe.indexOf("LastTimeLine.texts(")
        val autoComplete = observe.indexOf("// 5. Auto-Complete countdown")
        val collector = observe.indexOf("StreakFlame.streaks(this@MainActivity, pills, repo.localDb, repo.uiStateFlow, repo.setsLoggedFlow, app.prefs)")
        assertTrue(lastTime >= 0 && autoComplete > lastTime, "expected the Last time collector before 5. Auto-Complete")
        assertTrue(collector > autoComplete, "the flame collector must come after 5. Auto-Complete")
        assertTrue(observe.substring(collector).contains("StreakFlame.show(pills, shown, currentPalette)"))
        assertTrue("val pills = binding.profilePillsContainer" in observe.substring(autoComplete, collector))
        assertEquals(1, Regex("""StreakFlame\.streaks\(""").findAll(main).count())
    }

    @Test
    fun `the flame reads on IO through History's streak helper and rethrows cancellation`() {
        assertTrue(
            Regex("""withContext\(Dispatchers\.IO\) \{\s*db\.historyWeeklyStreakFor\(lifterId, nowMs, tz, HistoryCalendar\.resolveWeekStart\(weekStart\)\)\.current\s*}""")
                .containsMatchIn(flame)
        )
        // The read uses the key's zone; the device default is only sampled by the day tick.
        assertTrue("TimeZone.getTimeZone(key.tzId)" in flame)
        assertEquals(1, Regex("""TimeZone\.getDefault\(\)""").findAll(flame).count())
        assertTrue(Regex("""catch \(e: CancellationException\) \{\s*throw e\s*}""").containsMatchIn(flame))
        // The switch is re-read on resume and when a dialog such as Settings closes.
        assertTrue("onFragmentDetached" in flame && "Lifecycle.Event.ON_RESUME" in flame)
        // PR #200 removed the tryNewHistory preview switch, so awardsEnabled() always returns true.
        assertTrue("private fun awardsEnabled(prefs: SwonalPreferences): Boolean = true" in flame)
        assertTrue("tryNewHistory" !in main.substringAfter("private fun observeStateFlows()").substringBefore("\n    private fun resetHotPathCaches()"))
        // Only top-level dialogs closing re-check the switch, not a dialog's inner tabs and editors.
        assertTrue("registerFragmentLifecycleCallbacks(fragments, false)" in flame)
    }
}
