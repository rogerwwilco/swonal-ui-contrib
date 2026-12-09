package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.audio.SwonalSoundEngine.Cue
import com.swonal.kiosk.model.RepCuePolicy
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The rep sounds as SwonalRepository plays them from telemetry: a routine set's last reps close in,
 * the target rep is distinct, reps past it keep counting (and are logged), and the end-of-set chime
 * plays when the set is logged, after the weight-off cue rather than on top of it.
 */
class RepCountdownCuesTest {

    private class MemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private val seedJson = """
        {
          "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    /** A cue and when (System.nanoTime) it was emitted. */
    private data class Played(val cue: Cue, val atNs: Long)

    private fun withRepo(body: suspend (repo: SwonalRepository, played: List<Played>) -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-rep-cues-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:9" },
            scope = scope,
            uiAliveCheck = { true }
        )
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val repo = SwonalRepository(
            prefs = SwonalPreferences(context),
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        val played = CopyOnWriteArrayList<Played>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch {
            repo.effectsFlow.collect { if (it is KioskEffect.PlayCue) played += Played(it.cue, System.nanoTime()) }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                body(repo, played)
            }
        } finally {
            collector.cancel()
            localDaemon.stop()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    private suspend fun startRoutine(repo: SwonalRepository, targetReps: Int) {
        val ui = repo.uiStateFlow.value
        // The start publishes the routine before it resets the rep count: wait for the whole start,
        // or that reset could clear reps lifted right after the routine shows.
        val started = CompletableDeferred<Unit>()
        repo.afterWorkoutStartedForTest = { started.complete(Unit) }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = ui.users.first { it.name == "Alex" }.id,
                name = "Bench",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(
                            WorkoutBlockItem(
                                exerciseId = ui.exercises.first { it.name == "Bench Press" }.id,
                                sets = 2,
                                targetReps = targetReps,
                                targetWeightLb = 30.0
                            )
                        )
                    )
                )
            )
        )
        withTimeout(5_000) { started.await() }
        repo.afterWorkoutStartedForTest = null
        assertEquals(2, repo.uiStateFlow.value.routineSteps.size)
        assertTrue(repo.uiStateFlow.value.sessionState.activeSessionId != null)
    }

    private suspend fun loggedReps(repo: SwonalRepository): List<Int> =
        repo.localEngine.listSessions("u-alex").flatMap { s -> s.setLogs.map { it.repsCompleted } }

    /** Weight on, then one frame per board rep count in [counts]. */
    private fun lift(repo: SwonalRepository, counts: List<Int>) {
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 0))
        counts.forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
    }

    private fun List<Played>.repCues(): List<Cue> =
        map { it.cue }.filter { it == Cue.REP_COMPLETE || it == Cue.REP_CLOSING_IN || it == Cue.REP_TARGET_REACHED }

    @Test
    fun `routine set - last reps close in, the target rep is distinct, extra reps count and are logged`() = withRepo { repo, played ->
        startRoutine(repo, targetReps = 5)
        lift(repo, (1..7).toList())
        assertEquals(
            listOf(
                Cue.REP_COMPLETE, Cue.REP_COMPLETE, Cue.REP_CLOSING_IN, Cue.REP_CLOSING_IN,
                Cue.REP_TARGET_REACHED, Cue.REP_COMPLETE, Cue.REP_COMPLETE
            ),
            played.repCues()
        )
        // Reaching the target neither logs the set nor plays an end-of-set chime: the lifter is still going.
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps(repo))
        assertTrue(played.none { it.cue == Cue.SET_COMPLETE || it.cue == Cue.PERSONAL_RECORD })
        assertEquals(7, repo.setRepCountFlow.value)

        // Weight off (the V1 board zeroes its counter in that frame): the release auto-log logs all 7.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0))
        withTimeout(5_000) { while (played.none { it.cue == Cue.SET_COMPLETE || it.cue == Cue.PERSONAL_RECORD }) delay(20) }
        assertEquals(listOf(7), loggedReps(repo))
        // One end-of-set chime (the first set of a move is a PR here), after the weight-off cue has
        // had time to play instead of on top of it.
        val weightOff = played.single { it.cue == Cue.WEIGHT_DISENGAGE }
        val chimes = played.filter { it.cue == Cue.SET_COMPLETE || it.cue == Cue.PERSONAL_RECORD }
        assertEquals(1, chimes.size)
        val gapMs = (chimes.single().atNs - weightOff.atNs) / 1_000_000L
        assertTrue(gapMs >= RepCuePolicy.WEIGHT_OFF_CUE_GAP_MS - 50L, "chime ${gapMs} ms after the weight-off cue")
    }

    @Test
    fun `reps counted after a log and before the routine advances get no countdown cues`() = withRepo { repo, played ->
        startRoutine(repo, targetReps = 3)
        lift(repo, listOf(2, 3)) // weight still on
        // Complete & Log Set with the weight on. While the set is saved and before the routine
        // advances (or holds the step until the weight is off), the board counts three more reps:
        // they are not for the logged step's set.
        val pastLog = CompletableDeferred<Unit>()
        repo.beforeLogSetAdvanceForTest = {
            listOf(4, 5, 6).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            pastLog.complete(Unit)
        }
        repo.logCompletedSet()
        withTimeout(5_000) { pastLog.await() }
        repo.beforeLogSetAdvanceForTest = null
        withTimeout(5_000) { while (loggedReps(repo).isEmpty()) delay(20) }
        assertEquals(listOf(3), loggedReps(repo))
        assertEquals(
            listOf(
                Cue.REP_CLOSING_IN, Cue.REP_TARGET_REACHED, // set 1 (the V1's first rep comes late: 0 -> 2)
                Cue.REP_COMPLETE, Cue.REP_COMPLETE, Cue.REP_COMPLETE // logged, not yet advanced
            ),
            played.repCues()
        )

        // Weight off, then on to set 2: its reps count toward its own target again.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0))
        repo.stepRoutine(1)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        val before = played.repCues().size
        lift(repo, listOf(2, 3))
        assertEquals(listOf(Cue.REP_CLOSING_IN, Cue.REP_TARGET_REACHED), played.repCues().drop(before))
    }

    @Test
    fun `free lift - every rep plays the plain beep`() = withRepo { repo, played ->
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty())
        lift(repo, listOf(2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12))
        assertEquals(List(11) { Cue.REP_COMPLETE }, played.repCues())
    }

    @Test
    fun `a two-rep jump onto the target still plays the target cue`() = withRepo { repo, played ->
        startRoutine(repo, targetReps = 2)
        lift(repo, listOf(2, 3)) // the V1 reports its first rep late: 0 then 2
        assertEquals(listOf(Cue.REP_TARGET_REACHED, Cue.REP_COMPLETE), played.repCues())
    }

    @Test
    fun `a manual +1 moves the countdown - cues follow the corrected count, taps play no rep cue`() = withRepo { repo, played ->
        startRoutine(repo, targetReps = 5)
        lift(repo, listOf(1, 2)) // REP, REP
        // The board missed a rep: +1 makes the count 3, the screen's "3 / 5". The tap itself plays
        // no rep cue (the button's own click is the UI's).
        repo.adjustSetReps(+1)
        assertEquals(3, repo.setRepCountFlow.value)
        assertEquals(listOf(Cue.REP_COMPLETE, Cue.REP_COMPLETE), played.repCues())
        // Board 3 is the corrected 4: closing in. Board 4 is the corrected 5: the target rep.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 3))
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 4))
        assertEquals(
            listOf(Cue.REP_COMPLETE, Cue.REP_COMPLETE, Cue.REP_CLOSING_IN, Cue.REP_TARGET_REACHED),
            played.repCues()
        )
        // A −1 tap (back to 4) is silent too. The next board rep brings the count shown back up to
        // the target, so it plays the target cue again, as the screen reads "5 / 5" again.
        repo.adjustSetReps(-1)
        assertEquals(4, repo.setRepCountFlow.value)
        assertEquals(4, played.repCues().size)
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 5))
        assertEquals(5, repo.setRepCountFlow.value)
        assertEquals(5, played.repCues().size)
        assertEquals(Cue.REP_TARGET_REACHED, played.repCues().last())
    }
}
