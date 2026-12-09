package com.swonal.kiosk.engine

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.ExerciseCatalog
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.exportRestoreBundle
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.ExercisePref as P
import com.swonal.kiosk.model.RestTimerPrefs
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.util.Base64Compat
import androidx.sqlite.execSQL
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Path

class LocalWorkoutEngineTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var db: SwonalDatabase
    private lateinit var engine: LocalWorkoutEngine
    private val daemonWeights = mutableListOf<Triple<Double, String, Int>>()
    private var repsResetCount = 0

    @BeforeEach
    fun setUp() {
        val dbFile = tempDir.resolve("swonal_test.db").toFile()
        db = SwonalDatabase(dbFile.absolutePath)
        daemonWeights.clear()
        repsResetCount = 0
        engine = LocalWorkoutEngine(
            db = db,
            daemonSetWeight = { w, p, m -> daemonWeights += Triple(w, p, m) },
            daemonResetReps = { repsResetCount++ }
        )
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private fun loadBundledSeed(): String {
        val file = File("src/main/assets/seed/seed_catalog.json")
        assertTrue(file.exists(), "seed_catalog.json must exist in assets/seed")
        return file.readText()
    }

    /** Built-in exercises from packages/catalog (the APK gets a copy at build time). */
    private fun loadCatalog() = ExerciseCatalog.load(
        File("../../catalog/exercises.json").readText(),
        File("../../catalog/legacy-seed.json").readText()
    )

    @Test
    fun `initializes cold from bundled seed catalog with every catalog exercise, users, templates, and PRs`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        assertEquals(loadCatalog().entries.size, state.exercises.size)
        assertEquals(146, state.exercises.size)
        assertEquals(2, state.users.size)
        assertEquals(4, state.templates.size)
        assertEquals("Alex", state.users[0].name)
        assertEquals("Taylor", state.users[1].name)

        val alexPrs = engine.getPrs(state.users[0].id)
        assertEquals(12, alexPrs.size)
        assertTrue(state.exercises.all { !it.mediaUrl.isNullOrBlank() && it.mediaUrl!!.startsWith("/media/") })
    }

    @Test
    fun `overload suggestion stops at the daemon's weight range`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val bench = state.exercises.first { it.name == "Bench Press" }
        // One set per exercise: sets logged in the same instant have no defined "latest"
        val other = state.exercises.first { it.id != bench.id }
        val cap60 = WeightLimits(5.0, 60.0)
        val session = engine.createSession(alex.id, templateId = null)

        // 10 reps at 58 lb under a 60 lb cap: the bump stops at the cap (+2, not +5 to 63)
        engine.logSet(sessionId = session.id, userId = alex.id, exerciseId = bench.id, setNumber = 1,
            weightLb = 58.0, repsCompleted = 10, restSeconds = 0)
        val near = engine.getOverloadSuggestion(alex.id, bench.id, cap60)
        assertTrue(near.ready)
        assertEquals(60.0, near.recommendedWeightLb, 0.01)
        assertEquals(2.0, near.recommendedBumpLb, 0.01)

        // 10 reps at the cap: nothing to add, so the pill isn't offered ("+5 -> 65" did nothing)
        engine.logSet(sessionId = session.id, userId = alex.id, exerciseId = other.id, setNumber = 1,
            weightLb = 60.0, repsCompleted = 10, restSeconds = 0)
        val atCap = engine.getOverloadSuggestion(alex.id, other.id, cap60)
        assertFalse(atCap.ready)
        assertEquals(0.0, atCap.recommendedBumpLb, 0.01)
        assertEquals(60.0, atCap.recommendedWeightLb, 0.01)
        assertTrue(atCap.reason.contains("top of the weight range"), atCap.reason)

        // Without a reported range it is the old 5-200 lb behaviour
        val noRange = engine.getOverloadSuggestion(alex.id, other.id)
        assertTrue(noRange.ready)
        assertEquals(65.0, noRange.recommendedWeightLb, 0.01)
        assertEquals(5.0, noRange.recommendedBumpLb, 0.01)
    }

    @Test
    fun `logs sets, detects PRs, computes progressive overload, and rotates partner weight`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val taylor = state.users[1]
        val bench = state.exercises.first { it.name == "Bench Press" }

        val session = engine.createSession(alex.id, templateId = null)
        // Set 1: Alex's first logged Bench Press set. The seeded 65 lb record isn't a set, so the
        // PR log counts this as a "first", not a PR.
        val res1 = engine.logSet(
            sessionId = session.id,
            userId = alex.id,
            exerciseId = bench.id,
            setNumber = 1,
            mode = "standard",
            weightLb = 90.0,
            repsCompleted = 10,
            restSeconds = 45
        )
        assertFalse(res1.newPr)
        assertEquals(900.0, res1.totalVolume, 0.01)
        assertNotNull(engine.getSessionState().restTimerEndsAt)
        assertEquals(1, repsResetCount)

        // Overload after 10 reps at 90 lb recommends +5 lb
        val sug = engine.getOverloadSuggestion(alex.id, bench.id)
        assertTrue(sug.ready)
        assertEquals(5.0, sug.recommendedBumpLb, 0.01)
        assertEquals(95.0, sug.recommendedWeightLb, 0.01)

        // Enable Partner "Work In" mode and log Alex's next set -> rotates to Taylor at 85% of Taylor's 135 lb Bench PR = 115 lb
        engine.setPartnerMode(true, listOf(alex.id, taylor.id))
        val res2 = engine.logSet(
            sessionId = session.id,
            userId = alex.id,
            exerciseId = bench.id,
            setNumber = 2,
            mode = "chains",
            modifierPct = 20,
            weightLb = 85.0,
            repsCompleted = 8,
            restSeconds = 60
        )
        assertNotNull(res2.partnerRotation)
        assertEquals(taylor.id, res2.partnerRotation!!.rotatedToUserId)
        assertEquals(115.0, res2.partnerRotation!!.targetWeightLb, 0.01)
        assertEquals(1, daemonWeights.size)
        assertEquals(115.0, daemonWeights[0].first, 0.01)
        assertEquals("chains", daemonWeights[0].second)

        val completed = engine.completeSession(session.id)
        assertNotNull(completed?.completedAt)
        assertNull(engine.getSessionState().activeSessionId)
        assertEquals(1580.0, completed!!.totalVolume, 0.01)
    }

    @Test
    fun `logSet reports first time and the best a PR beat, for the celebration`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val bench = state.exercises.first { it.name == "Bench Press" }
        val session = engine.createSession(alex.id, templateId = null)
        var second = 0
        fun log(n: Int, w: Double, reps: Int, mode: String = "standard") = runBlocking {
            val res = engine.logSet(sessionId = session.id, userId = alex.id, exerciseId = bench.id, setNumber = n,
                mode = mode, weightLb = w, repsCompleted = reps, restSeconds = 0)
            // Sets in one millisecond replay in set-id order (random): give each its own past second,
            // in log order, so the next set (logged "now") always replays last. No sleeps.
            second++
            val iso = String.format(java.util.Locale.US, "2026-01-01T00:00:%02d.000Z", second)
            db.withDb { c ->
                c.execSQL("UPDATE set_logs SET timestamp = '$iso' WHERE id = '${res.setLog.id}'")
                c.execSQL("UPDATE pr_events SET achieved_at = '$iso', achieved_at_ms = ${IsoTime.parseUtcMs(iso)} WHERE set_log_id = '${res.setLog.id}'")
            }
            res
        }

        val first = log(1, 100.0, 8)
        assertTrue(first.firstTime)
        assertFalse(first.newPr)
        assertNull(first.previousBestWeightLb)

        val heavier = log(2, 110.0, 8, mode = "spotter")
        assertTrue(heavier.newPr, "a PR counts from any mode")
        assertFalse(heavier.firstTime)
        assertEquals(100.0, heavier.previousBestWeightLb!!, 0.001)
        assertEquals(8, heavier.previousBestReps)

        val moreReps = log(3, 110.0, 10)
        assertTrue(moreReps.newPr)
        assertEquals(110.0, moreReps.previousBestWeightLb!!, 0.001)
        assertEquals(8, moreReps.previousBestReps)

        val ordinary = log(4, 105.0, 12)
        assertFalse(ordinary.newPr)
        assertFalse(ordinary.firstTime)
        assertNull(ordinary.previousBestWeightLb)
    }

    @Test
    fun `refuses to delete an exercise a live routine uses, naming the routine`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val ex = engine.createExercise(name = "Guard Test Curl", muscleGroup = "Arms", accessory = "HANDLES")
        val tpl = engine.createTemplate(
            userId = alex.id,
            name = "Guard Test Arms Day",
            description = "",
            unit = "LB",
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(WorkoutBlockItem(exerciseId = ex.id, sets = 3, targetReps = 10, targetWeightLb = 30.0))
                )
            )
        )

        val refused = engine.deleteExercise(ex.id)
        assertTrue(refused.isFailure)
        assertTrue(refused.exceptionOrNull()!!.message!!.contains("Guard Test Arms Day"))
        assertTrue(engine.listExercises().any { it.id == ex.id }, "exercise must still exist")

        // Once the routine is deleted, the exercise can go
        assertTrue(engine.deleteTemplate(tpl.id))
        assertTrue(engine.deleteExercise(ex.id).isSuccess)
        assertTrue(engine.listExercises().none { it.id == ex.id })
    }

    @Test
    fun `refuses to delete an exercise whose routine blocks mention it but cannot be read`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val ex = engine.createExercise(name = "Guard Test Corrupt", muscleGroup = "Arms", accessory = "HANDLES")
        val tpl = engine.createTemplate(
            userId = alex.id,
            name = "Guard Test Corrupt Routine",
            description = "",
            unit = "LB",
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(WorkoutBlockItem(exerciseId = ex.id, sets = 3, targetReps = 10, targetWeightLb = 30.0))
                )
            )
        )
        db.withDb { c ->
            c.prepare("UPDATE workout_templates SET blocks_json = ? WHERE id = ?").useStmt { s ->
                s.bindText(1, """[{"items":[{"exerciseId":"${ex.id}"""")
                s.bindText(2, tpl.id)
                s.step()
            }
        }

        val refused = engine.deleteExercise(ex.id)
        assertTrue(refused.isFailure)
        assertTrue(refused.exceptionOrNull()!!.message!!.contains("Guard Test Corrupt Routine"))
        assertTrue(engine.listExercises().any { it.id == ex.id }, "exercise must still exist")
    }

    @Test
    fun `refuses to delete an exercise when a routine mentioning it has blocks of the wrong shape`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val ex = engine.createExercise(name = "Guard Test Shape", muscleGroup = "Arms", accessory = "HANDLES")
        val tpl = engine.createTemplate(
            userId = alex.id,
            name = "Guard Test Shape Routine",
            description = "",
            unit = "LB",
            blocks = listOf(WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = emptyList()))
        )
        fun setBlocksJson(json: String) = runBlocking {
            db.withDb { c ->
                c.prepare("UPDATE workout_templates SET blocks_json = ? WHERE id = ?").useStmt { s ->
                    s.bindText(1, json)
                    s.bindText(2, tpl.id)
                    s.step()
                }
            }
        }
        val id = ex.id
        // Each of these decodes into WorkoutBlock without error (unknown keys ignored,
        // items defaulting to []), so a check on the decoded blocks would let them through.
        val wrongShapes = listOf(
            """[{"exerciseId":"$id"}]""",
            """[{"items":null,"note":"$id"}]""",
            """[{"items":[{"exerciseId":["$id"]}]}]""",
            """[{"items":[{"note":"$id"}]}]""",
            """[{"items":[["$id"]]}]""",
            """{"items":[{"exerciseId":"$id"}]}""",
        )
        for (json in wrongShapes) {
            setBlocksJson(json)
            val refused = engine.deleteExercise(ex.id)
            assertTrue(refused.isFailure, "delete must be refused for $json")
            assertTrue(refused.exceptionOrNull()!!.message!!.contains("Guard Test Shape Routine"), json)
        }
        assertTrue(engine.listExercises().any { it.id == ex.id }, "exercise must still exist")

        // JSON may escape any character (\u0061 = "a"): the decoded id still counts, in a
        // well-formed item and in a wrong-shaped routine alike.
        val escapedId = "\\u%04x".format(id[0].code) + id.substring(1)
        for (json in listOf(
            """[{"items":[{"exerciseId":"$escapedId"}]}]""",
            """[{"items":null,"note":"$escapedId"}]""",
        )) {
            setBlocksJson(json)
            assertTrue(engine.deleteExercise(ex.id).isFailure, "delete must be refused for $json")
        }

        // Well-formed blocks that only mention the id outside an exerciseId don't block it
        setBlocksJson("""[{"blockType":"STRAIGHT_SET","items":[],"note":"$id"},""" +
            """{"blockType":"STRAIGHT_SET","items":[{"exerciseId":"some-other-id","note":"$id"}]}]""")
        assertTrue(engine.deleteExercise(ex.id).isSuccess)
    }

    @Test
    fun `refuses to delete an exercise the queued workout uses until it is dismissed`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val ex = engine.createExercise(name = "Guard Test Queued Curl", muscleGroup = "Arms", accessory = "HANDLES")
        val tpl = engine.createTemplate(
            userId = alex.id,
            name = "Guard Test Queued Day",
            description = "",
            unit = "LB",
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(WorkoutBlockItem(exerciseId = ex.id, sets = 3, targetReps = 10, targetWeightLb = 30.0))
                )
            )
        )
        assertNotNull(engine.queueTemplate(tpl.id))
        // The queued copy keeps the exercise even once the routine itself is gone
        assertTrue(engine.deleteTemplate(tpl.id))

        val refused = engine.deleteExercise(ex.id)
        assertTrue(refused.isFailure)
        assertEquals(
            "Cannot delete exercise: used by the queued workout \"Guard Test Queued Day\". Start or dismiss it first.",
            refused.exceptionOrNull()!!.message
        )
        assertTrue(engine.listExercises().any { it.id == ex.id }, "exercise must still exist")

        engine.clearQueuedWorkout()
        assertTrue(engine.deleteExercise(ex.id).isSuccess)
    }

    @Test
    fun `a set with 0 reps is logged but never becomes a PR`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val withPr = engine.getPrs(alex.id).map { it.exerciseId }.toSet()
        val fresh = state.exercises.first { it.id !in withPr }
        val bench = state.exercises.first { it.name == "Bench Press" }
        val benchPrBefore = engine.getPrs(alex.id).first { it.exerciseId == bench.id }
        val session = engine.createSession(alex.id, templateId = null)

        // First-ever set for this exercise, 0 reps: no PR row is created
        val first = engine.logSet(
            sessionId = session.id, userId = alex.id, exerciseId = fresh.id,
            setNumber = 1, weightLb = 150.0, repsCompleted = 0, restSeconds = 0
        )
        assertFalse(first.newPr)
        assertTrue(engine.getPrs(alex.id).none { it.exerciseId == fresh.id })
        assertEquals(0, first.setLog.repsCompleted)
        assertEquals(0.0, first.totalVolume, 0.01)

        // 0 reps above the existing PR weight leaves the PR untouched
        val heavy = engine.logSet(
            sessionId = session.id, userId = alex.id, exerciseId = bench.id,
            setNumber = 1, weightLb = benchPrBefore.maxWeightLb + 50.0, repsCompleted = 0, restSeconds = 0
        )
        assertFalse(heavy.newPr)
        val benchPrAfter = engine.getPrs(alex.id).first { it.exerciseId == bench.id }
        assertEquals(benchPrBefore.maxWeightLb, benchPrAfter.maxWeightLb, 0.001)
        assertEquals(benchPrBefore.oneRepMaxEst, benchPrAfter.oneRepMaxEst, 0.001)

        // A real set on the fresh exercise creates its record; it's a "first", not a PR
        val real = engine.logSet(
            sessionId = session.id, userId = alex.id, exerciseId = fresh.id,
            setNumber = 2, weightLb = 40.0, repsCompleted = 8, restSeconds = 0
        )
        assertFalse(real.newPr)
        assertEquals(40.0, engine.getPrs(alex.id).first { it.exerciseId == fresh.id }.maxWeightLb, 0.001)
    }

    @Test
    fun `escapes CSV formulas, converts KG routine weights on create, and vacuums SQLite backup`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val customEx = engine.createExercise(name = "=CMD|'/C calc'!A0", muscleGroup = "Chest", accessory = "HANDLES")

        val tpl = engine.createTemplate(
            userId = alex.id,
            name = "Metric Routine",
            description = "Test",
            unit = "KG",
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(WorkoutBlockItem(exerciseId = customEx.id, sets = 2, targetReps = 10, targetWeightLb = 20.0))
                )
            ),
            scheduleDays = listOf(1, 3, 5)
        )
        // 20 kg ~= 44.0 lb stored canonically
        assertTrue(tpl.blocks[0].items[0].targetWeightLb in 43.5..44.5)
        assertEquals(listOf(1, 3, 5), tpl.scheduleDays)

        val sess = engine.createSession(alex.id, tpl.id)
        engine.logSet(sess.id, alex.id, customEx.id, 1, "standard", 0, 45.0, 10, null, 0)

        val csv = engine.exportSessionsCsv(alex.id)
        assertTrue(csv.contains("\"'=CMD|'/C calc'!A0\""), "CSV formula cell must be apostrophe-escaped")

        val jsonExport = engine.exportSessionsJson(alex.id)
        assertTrue(jsonExport.contains("\"TraditionalStrengthTraining\""))

        val backupFile = tempDir.resolve("backup.db").toFile()
        engine.exportSqliteBackup(backupFile)
        assertTrue(backupFile.exists() && backupFile.length() > 4096)

        // Verify the backup SQLite file opens cleanly with BundledSQLiteDriver
        val reopened = SwonalDatabase(backupFile.absolutePath)
        try {
            assertEquals(loadCatalog().entries.size + 1, reopened.listExercises().size)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `local PBKDF2 passcode lock verifies hashes, locks out after 5 failures, and Base64Compat works`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAuthStatus(isLoopbackClient = false)
        assertFalse(initial.enabled)
        assertTrue(initial.authenticated)

        val enabled = engine.configureAuth(enabled = true, passcode = "8675", trustLocalhost = true)
        assertTrue(enabled.enabled)

        assertTrue(engine.verifyPasscode("8675", "192.168.1.55").getOrThrow())
        repeat(5) {
            assertFalse(engine.verifyPasscode("0000", "192.168.1.55").getOrThrow())
        }
        val lockedOut = engine.verifyPasscode("8675", "192.168.1.55")
        assertTrue(lockedOut.isFailure)

        val raw = "Swonal Standalone Sync Payload 123!".toByteArray(Charsets.UTF_8)
        val b64Url = Base64Compat.encodeUrlNoPadding(raw)
        assertFalse(b64Url.contains('='))
        assertEquals(String(raw, Charsets.UTF_8), String(Base64Compat.decode(b64Url), Charsets.UTF_8))

        val nowMs = 1763980000123L
        val iso = IsoTime.formatUtc(nowMs)
        assertEquals(nowMs, IsoTime.parseUtcMs(iso))
    }

    @Test
    fun `auto-complete set timer is per profile, Off by default and normalized`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true)
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val taylor = state.users[1]

        assertEquals(0, engine.getAutoCompleteTimerSec(alex.id))
        assertEquals(7, engine.setAutoCompleteTimerSec(alex.id, 7))
        assertEquals(7, engine.getAutoCompleteTimerSec(alex.id))
        assertEquals(0, engine.getAutoCompleteTimerSec(taylor.id))

        assertEquals(60, engine.setAutoCompleteTimerSec(taylor.id, 999))
        assertEquals(60, engine.getAutoCompleteTimerSec(taylor.id))
        assertEquals(0, engine.setAutoCompleteTimerSec(alex.id, 0))
        assertEquals(0, engine.getAutoCompleteTimerSec(alex.id))
    }

    @Test
    fun `rest timer settings are per profile, On with 60 s by default, and normalized`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true)
        val (alex, taylor) = engine.getAppState(daemonConnected = true).users

        assertEquals(RestTimerPrefs(enabled = true, defaultSec = 60), engine.getRestTimerPrefs(alex.id))
        assertEquals(false, engine.setRestTimerEnabled(alex.id, false))
        assertEquals(45, engine.setDefaultRestSec(alex.id, 45))
        assertEquals(RestTimerPrefs(false, 45), engine.getRestTimerPrefs(alex.id))
        assertEquals(RestTimerPrefs(), engine.getRestTimerPrefs(taylor.id), "another profile keeps its own")

        assertEquals(600, engine.setDefaultRestSec(taylor.id, 9999))
        assertEquals(RestTimerPrefs(true, 600), engine.getRestTimerPrefs(taylor.id))
        assertEquals(0, engine.setDefaultRestSec(taylor.id, -1))
        assertEquals(RestTimerPrefs(true, 0), engine.getRestTimerPrefs(taylor.id))
    }

    @Test
    fun `saving one rest timer setting leaves the other as stored`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true)
        val alex = engine.getAppState(daemonConnected = true).users.first()

        engine.setRestTimerEnabled(alex.id, false)
        engine.setDefaultRestSec(alex.id, 90)
        // Default Rest changed: the timer stays Off.
        engine.setDefaultRestSec(alex.id, 45)
        assertEquals(RestTimerPrefs(enabled = false, defaultSec = 45), engine.getRestTimerPrefs(alex.id))
        // Turned On: the Default Rest stays 45.
        engine.setRestTimerEnabled(alex.id, true)
        assertEquals(RestTimerPrefs(enabled = true, defaultSec = 45), engine.getRestTimerPrefs(alex.id))
    }

    @Test
    fun `a logged set starts the rest its lifter's rest timer setting picks`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val (alex, taylor) = state.users
        val bench = state.exercises.first { it.name == "Bench Press" }
        val session = engine.createSession(alex.id, templateId = null)
        var setNo = 0

        /** Logs a set and returns the rest it started, in whole seconds (0 = none). */
        suspend fun restAfter(userId: String, restSeconds: Int?, remote: Boolean = false): Int {
            engine.setRestTimer(null)
            val before = System.currentTimeMillis()
            engine.logSet(
                sessionId = session.id, userId = userId, exerciseId = bench.id, setNumber = ++setNo,
                weightLb = 40.0, repsCompleted = 8, restSeconds = restSeconds, remote = remote
            )
            val endsAt = engine.getSessionState().restTimerEndsAt ?: return 0
            return Math.round((endsAt - before) / 1000.0).toInt()
        }

        // Defaults: Free Lift rests 60 s (as before); a routine step its own rest.
        assertEquals(60, restAfter(alex.id, null))
        assertEquals(75, restAfter(alex.id, 75))
        assertEquals(0, restAfter(alex.id, 0), "a block set to no rest stays without one")

        // A Default Rest of 30 s: Free Lift follows it, a routine block's own rest still wins.
        engine.setDefaultRestSec(alex.id, 30)
        assertEquals(30, restAfter(alex.id, null))
        assertEquals(30, restAfter(alex.id, null, remote = true), "a Companion Free Lift set (no rest sent)")
        assertEquals(75, restAfter(alex.id, 75))

        // Off: no rest after any set, local or remote, routine or Free Lift.
        engine.setRestTimerEnabled(alex.id, false)
        assertEquals(0, restAfter(alex.id, null))
        assertEquals(0, restAfter(alex.id, 75))
        assertEquals(0, restAfter(alex.id, 75, remote = true))

        // The logged lifter's setting decides: Taylor's set (defaults) still rests.
        assertEquals(60, restAfter(taylor.id, null))
        assertEquals(90, restAfter(taylor.id, 90))

        // A set posted without a lifter to Alex's workout while Taylor's is the active one is its
        // owner's (read before the insert): Alex's Off, not Taylor's On.
        engine.createSession(taylor.id, templateId = null)
        assertEquals(taylor.id, engine.getSessionState().activeUserId)
        engine.setRestTimer(null)
        engine.logSet(
            sessionId = session.id, exerciseId = bench.id, setNumber = ++setNo,
            weightLb = 40.0, repsCompleted = 8, restSeconds = null, remote = true
        )
        assertNull(engine.getSessionState().restTimerEndsAt)

        // The setting can't be read (its table is gone): the set still logs, with On and the 60 s
        // default, so a routine step's own rest or 60 s in Free Lift.
        db.withDb { c -> c.execSQL("ALTER TABLE app_settings RENAME TO app_settings_away") }
        try {
            assertEquals(60, restAfter(alex.id, null))
            assertEquals(75, restAfter(alex.id, 75))
        } finally {
            db.withDb { c -> c.execSQL("ALTER TABLE app_settings_away RENAME TO app_settings") }
        }
        assertEquals(0, restAfter(alex.id, null), "readable again: Alex's Off")
    }

    @Test
    fun `Work-In partners each rest by their own setting, the logging lifter's`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val (alex, taylor) = state.users
        val bench = state.exercises.first { it.name == "Bench Press" }
        engine.setRestTimerEnabled(alex.id, false)
        engine.setDefaultRestSec(taylor.id, 30)
        val session = engine.createSession(alex.id, templateId = null)
        engine.setPartnerMode(true, listOf(alex.id, taylor.id))
        assertEquals(alex.id, engine.getSessionState().activeUserId)

        /** The active lifter logs a Free Lift set on the kiosk; returns the rest it started (0 = none) and who is up next. */
        suspend fun logActive(setNumber: Int): Pair<Int, String?> {
            engine.setRestTimer(null)
            val before = System.currentTimeMillis()
            engine.logSet(
                sessionId = session.id, exerciseId = bench.id, setNumber = setNumber,
                weightLb = 40.0, repsCompleted = 8, restSeconds = null
            )
            val s = engine.getSessionState()
            val rest = s.restTimerEndsAt?.let { Math.round((it - before) / 1000.0).toInt() } ?: 0
            return rest to s.activeUserId
        }

        // Alex (Off) logs: no rest, and Taylor is up.
        assertEquals(0 to taylor.id, logActive(1))
        // Taylor (On, 30 s) logs: 30 s, not Alex's Off, and Alex is up again.
        assertEquals(30 to alex.id, logActive(1))
        assertEquals(0 to taylor.id, logActive(2))
    }

    private fun singleItemBlock(exerciseId: String) = listOf(
        WorkoutBlock(
            blockType = "STRAIGHT_SET",
            restSeconds = 60,
            items = listOf(WorkoutBlockItem(exerciseId = exerciseId, sets = 2, targetReps = 10, targetWeightLb = 30.0))
        )
    )

    @Test
    fun `rejects routines that reference unknown or deleted exercises`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val valid = engine.getAppState(daemonConnected = true).exercises.first()
        val bogus = "00000000-0000-4000-8000-000000000000"

        val createErr = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.createTemplate(alex.id, "Typo", null, singleItemBlock(valid.id) + singleItemBlock(bogus)) }
        }
        assertTrue(createErr.message!!.contains(bogus))

        val tpl = engine.createTemplate(alex.id, "Valid", null, singleItemBlock(valid.id))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.updateTemplate(tpl.id, blocks = singleItemBlock(bogus)) }
        }
        val unchanged = engine.listTemplates(alex.id).first { it.id == tpl.id }
        assertEquals(valid.id, unchanged.blocks[0].items[0].exerciseId)

        val doomed = engine.createExercise(name = "Soon deleted", muscleGroup = "Test", accessory = "HANDLES")
        assertTrue(engine.deleteExercise(doomed.id).isSuccess)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.createTemplate(alex.id, "Uses deleted", null, singleItemBlock(doomed.id)) }
        }
    }

    @Test
    fun `queueTemplate refuses a routine whose exercise was deleted, and queues nothing`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val valid = engine.getAppState(daemonConnected = true).exercises.first()
        val doomed = engine.createExercise(name = "Queued then deleted", muscleGroup = "Test", accessory = "HANDLES")
        assertTrue(engine.deleteExercise(doomed.id).isSuccess)
        // Saved without validation (as sync/restore and older versions did), so it still points at
        // the deleted exercise.
        val tpl = db.createTemplate(alex.id, "Stale routine", null, singleItemBlock(valid.id) + singleItemBlock(doomed.id))
        engine.clearQueuedWorkout()

        val err = assertThrows(UnknownExerciseException::class.java) {
            runBlocking { engine.queueTemplate(tpl.id, alex.id) }
        }
        assertEquals(listOf(doomed.id), err.exerciseIds)
        assertEquals("${UnknownExerciseException.QUEUE_PREFIX}: ${doomed.id}", err.message)
        assertNull(engine.getSessionState().queuedWorkout)

        // A routine whose exercises all exist still queues.
        val ok = engine.createTemplate(alex.id, "Fine routine", null, singleItemBlock(valid.id))
        assertEquals(ok.id, engine.queueTemplate(ok.id, alex.id)?.templateId)
        assertEquals(ok.id, engine.getSessionState().queuedWorkout?.templateId)
    }

    @Test
    fun `a routine queued twice in the same millisecond gets a distinct queuedAt, so clearing the first keeps the second`() = runBlocking<Unit> {
        val frozenMs = 1_800_000_000_000L
        engine = LocalWorkoutEngine(db = db, queuedAtClockMs = { frozenMs })
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val valid = engine.getAppState(daemonConnected = true).exercises.first()
        val tpl = engine.createTemplate(alex.id, "Twice", null, singleItemBlock(valid.id))

        val a = engine.queueTemplate(tpl.id, alex.id)!!
        val b = engine.queueTemplate(tpl.id, alex.id)!!
        assertNotEquals(a.queuedAt, b.queuedAt)
        assertTrue(IsoTime.parseUtcMs(b.queuedAt) > IsoTime.parseUtcMs(a.queuedAt))

        // The start of A clears only A: B, queued after it, stays.
        assertFalse(engine.clearQueuedWorkoutIf(a))
        assertEquals(b, engine.getSessionState().queuedWorkout)
        assertTrue(engine.clearQueuedWorkoutIf(b))
        assertNull(engine.getSessionState().queuedWorkout)
    }

    @Test
    fun `database checks routine exercises in one query inside the write transaction`() = runBlocking<Unit> {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val valid = engine.getAppState(daemonConnected = true).exercises.take(2)
        val bogus = "00000000-0000-4000-8000-00000000beef"
        val before = db.listTemplates(alex.id).size

        // Several ids (valid, repeated, unknown) -> only the unknown one is reported, nothing is written.
        val blocks = singleItemBlock(valid[0].id) + singleItemBlock(valid[1].id) +
            singleItemBlock(valid[0].id) + singleItemBlock(bogus)
        val err = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { db.createTemplate(alex.id, "Mixed", null, blocks, requireKnownExercises = true) }
        }
        assertEquals("Unknown exercise id(s): $bogus", err.message)
        assertEquals(before, db.listTemplates(alex.id).size)

        // Sync/restore callers keep the old lenient behaviour (flag off by default).
        val lenient = db.createTemplate(alex.id, "Lenient", null, singleItemBlock(bogus))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { db.updateTemplate(lenient.id, blocks = singleItemBlock(bogus), requireKnownExercises = true) }
        }
    }

    @Test
    fun `a set without a lifter goes to the active lifter only in the active session`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val (alex, taylor) = engine.listUsers().let { it[0] to it[1] }
        val bench = engine.getAppState(daemonConnected = true).exercises.first { it.name == "Bench Press" }
        val alexSession = engine.createSession(alex.id, templateId = null)
        engine.setActiveUser(taylor.id)
        val taylorSession = engine.createSession(taylor.id, templateId = null)
        assertEquals(taylorSession.id, engine.getSessionState().activeSessionId)

        // Posted to Alex's older session: Taylor being active doesn't make it Taylor's set.
        val toAlex = engine.logSet(alexSession.id, null, bench.id, 1, "standard", 0, 50.0, 5, null, 0)
        assertEquals(alex.id, toAlex.setLog.userId)
        // The active session takes the active lifter; an explicit partner lifter is kept.
        val toTaylor = engine.logSet(taylorSession.id, null, bench.id, 1, "standard", 0, 40.0, 5, null, 0)
        assertEquals(taylor.id, toTaylor.setLog.userId)
        val partner = engine.logSet(alexSession.id, taylor.id, bench.id, 2, "standard", 0, 40.0, 5, null, 0)
        assertEquals(taylor.id, partner.setLog.userId)

        val stored = db.getSessionWithLogs(alexSession.id)!!.setLogs.associate { it.id to it.userId }
        assertEquals(mapOf(toAlex.setLog.id to alex.id, partner.setLog.id to taylor.id), stored)

        // An explicit lifter must be a live profile, as on the server: unknown or deleted is refused
        // before anything is written.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.logSet(alexSession.id, "no-such-user", bench.id, 3, "standard", 0, 40.0, 5, null, 0) }
        }
        assertTrue(engine.deleteUser(taylor.id))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { engine.logSet(alexSession.id, taylor.id, bench.id, 3, "standard", 0, 40.0, 5, null, 0) }
        }
        assertEquals(2, db.getSessionWithLogs(alexSession.id)!!.setLogs.size)
    }

    @Test
    fun `removing a Work In partner keeps later sets with the active lifter`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val (alex, taylor) = engine.listUsers().let { it[0] to it[1] }
        val bench = engine.getAppState(daemonConnected = true).exercises.first { it.name == "Bench Press" }
        engine.setActiveUser(alex.id)
        val session = engine.createSession(alex.id, templateId = null)
        engine.setPartnerMode(true, listOf(alex.id, taylor.id))
        // Removing Taylor ends Work In before the next set.
        assertTrue(engine.deleteUser(taylor.id))
        assertEquals(alex.id, engine.getSessionState().activeUserId)

        // Alex remains active across both sets.
        val first = engine.logSet(session.id, null, bench.id, 1, "standard", 0, 50.0, 5, null, 0)
        assertEquals(alex.id, first.setLog.userId)
        assertNull(first.partnerRotation)
        assertEquals(alex.id, engine.getSessionState().activeUserId)

        val second = engine.logSet(session.id, null, bench.id, 2, "standard", 0, 50.0, 5, null, 0)
        assertEquals(alex.id, second.setLog.userId)
        val stored = db.getSessionWithLogs(session.id)!!.setLogs.map { it.userId }
        assertEquals(listOf(alex.id, alex.id), stored)
    }

    @Test
    fun `exercise prefs are stored per lifter and per exercise and upsert in place`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val taylor = state.users[1]
        val bench = state.exercises[0]
        val row = state.exercises[1]

        assertNull(engine.getExercisePref(alex.id, bench.id))

        engine.saveExercisePref(
            com.swonal.kiosk.model.ExercisePref(
                userId = alex.id, exerciseId = bench.id, weightLb = 60.0, mode = "CHAINS",
                modifierPct = 30, accessory = "bar", lastReps = 9, lastTargetReps = 10
            )
        )
        engine.saveExercisePref(
            com.swonal.kiosk.model.ExercisePref(
                userId = taylor.id, exerciseId = bench.id, weightLb = 35.0, lastReps = 12, lastTargetReps = null
            )
        )

        val alexBench = engine.getExercisePref(alex.id, bench.id)
        assertNotNull(alexBench)
        assertEquals(60.0, alexBench!!.weightLb)
        assertEquals("chains", alexBench.mode)
        assertEquals(30, alexBench.modifierPct)
        assertEquals("BAR", alexBench.accessory)
        assertEquals(9, alexBench.lastReps)
        assertEquals(10, alexBench.lastTargetReps)

        val taylorBench = engine.getExercisePref(taylor.id, bench.id)
        assertEquals(35.0, taylorBench!!.weightLb)
        assertNull(taylorBench.lastTargetReps)
        assertNull(engine.getExercisePref(alex.id, row.id))

        // Upsert replaces the row for the same lifter+exercise
        engine.saveExercisePref(alexBench.copy(weightLb = 57.0, mode = "standard", modifierPct = 0, lastTargetReps = null))
        val updated = engine.getExercisePref(alex.id, bench.id)!!
        assertEquals(57.0, updated.weightLb)
        assertEquals("standard", updated.mode)
        assertNull(updated.lastTargetReps)
    }

    @Test
    fun `exercise prefs are kept apart for Free Lift and each routine rep goal`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val bench = state.exercises[0]

        engine.saveExercisePref(P(alex.id, bench.id, weightLb = 150.0, lastReps = 1)) // heavy Free Lift single
        Thread.sleep(5)
        engine.saveExercisePref(P(alex.id, bench.id, weightLb = 95.0, lastReps = 12, lastTargetReps = 12, scope = P.routineScope(12)))
        Thread.sleep(5)
        engine.saveExercisePref(P(alex.id, bench.id, weightLb = 120.0, accessory = "ROPE", lastReps = 5, lastTargetReps = 5, scope = P.routineScope(5)))

        assertEquals(150.0, engine.getExercisePref(alex.id, bench.id)?.weightLb)
        assertEquals(95.0, engine.getExercisePref(alex.id, bench.id, P.routineScope(12))?.weightLb)
        assertEquals(120.0, engine.getExercisePref(alex.id, bench.id, P.routineScope(5))?.weightLb)
        assertNull(engine.getExercisePref(alex.id, bench.id, P.routineScope(8)))
        // Most recent in any scope (used for the last attachment)
        val recent = engine.getMostRecentExercisePref(alex.id, bench.id)
        assertEquals(P.routineScope(5), recent?.scope)
        assertEquals("ROPE", recent?.accessory)
        // A newer Free Lift set: the routine-only lookup (routine attachments) still ignores it
        Thread.sleep(5)
        engine.saveExercisePref(P(alex.id, bench.id, weightLb = 140.0, accessory = "HANDLES", lastReps = 2))
        assertEquals(P.SCOPE_FREE_LIFT, engine.getMostRecentExercisePref(alex.id, bench.id)?.scope)
        val routineRecent = engine.getMostRecentExercisePref(alex.id, bench.id, routineOnly = true)
        assertEquals(P.routineScope(5), routineRecent?.scope)
        assertEquals("ROPE", routineRecent?.accessory)
    }

    @Test
    fun `pre-release exercise_prefs rows carry over to scoped settings`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val bench = state.exercises[0]
        val row = state.exercises[1]
        val path = tempDir.resolve("swonal_test.db").toFile().absolutePath
        db.close()
        // The table as earlier builds of this feature created it: one row per lifter and exercise
        androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(path).let { c ->
            try {
                c.execSQL(
                    """
                    CREATE TABLE exercise_prefs (
                        user_id TEXT NOT NULL, exercise_id TEXT NOT NULL, weight_lb REAL NOT NULL,
                        mode TEXT NOT NULL DEFAULT 'standard', modifier_pct INTEGER NOT NULL DEFAULT 0,
                        accessory TEXT NOT NULL DEFAULT 'HANDLES', last_reps INTEGER, last_target_reps INTEGER,
                        updated_at TEXT NOT NULL, updated_at_ms INTEGER NOT NULL, PRIMARY KEY(user_id, exercise_id)
                    );
                    """.trimIndent()
                )
                c.execSQL("INSERT INTO exercise_prefs VALUES ('${alex.id}', '${bench.id}', 60.0, 'standard', 0, 'BAR', 9, 10, 'x', 1);")
                c.execSQL("INSERT INTO exercise_prefs VALUES ('${alex.id}', '${row.id}', 35.0, 'chains', 25, 'ROPE', 8, NULL, 'x', 2);")
                // A row whose lifter no longer exists is dropped instead of failing the upgrade
                c.execSQL("INSERT INTO exercise_prefs VALUES ('gone-user', '${row.id}', 35.0, 'standard', 0, 'ROPE', 8, NULL, 'x', 3);")
            } finally {
                c.close()
            }
        }
        db = SwonalDatabase(path)
        engine = LocalWorkoutEngine(db = db)
        assertEquals(60.0, engine.getExercisePref(alex.id, bench.id, P.routineScope(10))?.weightLb)
        assertNull(engine.getExercisePref(alex.id, bench.id))
        val freeRow = engine.getExercisePref(alex.id, row.id)
        assertEquals(35.0, freeRow?.weightLb)
        assertEquals("chains", freeRow?.mode)
        assertNull(engine.getMostRecentExercisePref("gone-user", row.id))
    }

    @Test
    fun `a pre-release routine row's attachment carries over as the lifter's remembered attachment`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val row = state.exercises[1]
        val path = tempDir.resolve("swonal_test.db").toFile().absolutePath
        db.close()
        androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(path).let { c ->
            try {
                c.execSQL(
                    """
                    CREATE TABLE exercise_prefs (
                        user_id TEXT NOT NULL, exercise_id TEXT NOT NULL, weight_lb REAL NOT NULL,
                        mode TEXT NOT NULL DEFAULT 'standard', modifier_pct INTEGER NOT NULL DEFAULT 0,
                        accessory TEXT NOT NULL DEFAULT 'HANDLES', last_reps INTEGER, last_target_reps INTEGER,
                        updated_at TEXT NOT NULL, updated_at_ms INTEGER NOT NULL, PRIMARY KEY(user_id, exercise_id)
                    );
                    """.trimIndent()
                )
                c.execSQL("INSERT INTO exercise_prefs VALUES ('${alex.id}', '${row.id}', 45.0, 'standard', 0, 'ROPE', 9, 10, 'x', 1);")
            } finally {
                c.close()
            }
        }
        db = SwonalDatabase(path)
        engine = LocalWorkoutEngine(db = db)
        // The weight stays the routine's own; the attachment is also the lifter's remembered one
        assertEquals(45.0, engine.getExercisePref(alex.id, row.id, P.routineScope(10))?.weightLb)
        assertEquals("ROPE", engine.getExercisePref(alex.id, row.id, P.SCOPE_ATTACHMENT)?.accessory)
        assertNull(engine.getExercisePref(alex.id, row.id))
        assertEquals(
            "ROPE",
            com.swonal.kiosk.model.ExerciseSettingsPolicy.rememberedAccessories(engine.listExercisePrefs())[
                com.swonal.kiosk.model.ExerciseSettingsPolicy.rememberedAccessoryKey(alex.id, row.id)
            ]
        )
    }

    @Test
    fun `latest exercise pref returns the lifter's most recently used exercise`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val taylor = state.users[1]
        assertNull(engine.getLatestExercisePref(alex.id))

        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref(alex.id, state.exercises[0].id, weightLb = 40.0))
        Thread.sleep(5)
        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref(alex.id, state.exercises[1].id, weightLb = 30.0))
        Thread.sleep(5)
        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref(taylor.id, state.exercises[2].id, weightLb = 25.0))

        assertEquals(state.exercises[1].id, engine.getLatestExercisePref(alex.id)?.exerciseId)
        assertEquals(state.exercises[2].id, engine.getLatestExercisePref(taylor.id)?.exerciseId)

        // Re-using an older exercise makes it the latest again
        Thread.sleep(5)
        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref(alex.id, state.exercises[0].id, weightLb = 42.0))
        val latest = engine.getLatestExercisePref(alex.id)
        assertEquals(state.exercises[0].id, latest?.exerciseId)
        assertEquals(42.0, latest?.weightLb)

        // Routine memory never counts (launch reopens Free Lift), even when it is newer
        Thread.sleep(5)
        engine.saveExercisePref(
            com.swonal.kiosk.model.ExercisePref(
                alex.id, state.exercises[3].id, weightLb = 55.0,
                scope = com.swonal.kiosk.model.ExercisePref.routineScope(8)
            )
        )
        assertEquals(state.exercises[0].id, engine.getLatestExercisePref(alex.id)?.exerciseId)
        // A newer routine row never displaces a lifter's Free Lift exercise
        Thread.sleep(5)
        engine.saveExercisePref(
            com.swonal.kiosk.model.ExercisePref(
                taylor.id, state.exercises[3].id, weightLb = 20.0,
                scope = com.swonal.kiosk.model.ExercisePref.routineScope(12)
            )
        )
        assertEquals(state.exercises[2].id, engine.getLatestExercisePref(taylor.id)?.exerciseId)
        // A lifter with only routine memory has no latest Free Lift exercise
        val sam = engine.createUser(name = "Sam")
        engine.saveExercisePref(
            com.swonal.kiosk.model.ExercisePref(
                sam.id, state.exercises[1].id, weightLb = 35.0,
                scope = com.swonal.kiosk.model.ExercisePref.routineScope(10)
            )
        )
        assertNull(engine.getLatestExercisePref(sam.id))
    }

    @Test
    fun `the attachment-only memory row never comes back as remembered weight settings`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val bench = state.exercises[0]
        engine.saveExercisePref(com.swonal.kiosk.model.ExercisePref(alex.id, bench.id, weightLb = 40.0, accessory = "HANDLES"))
        Thread.sleep(5)
        engine.saveExercisePref(
            com.swonal.kiosk.model.ExercisePref(alex.id, bench.id, weightLb = 55.0, accessory = "ROPE", scope = P.routineScope(8))
        )
        Thread.sleep(5)
        engine.saveExercisePref(
            com.swonal.kiosk.model.ExercisePref(alex.id, bench.id, weightLb = 99.0, accessory = "BAR", scope = P.SCOPE_ATTACHMENT)
        )
        // Any weight-bearing row: the newest one that isn't the attachment memory
        assertEquals(P.routineScope(8), engine.getMostRecentExercisePref(alex.id, bench.id)?.scope)
        // Routine rep-goal rows only
        assertEquals(P.routineScope(8), engine.getMostRecentExercisePref(alex.id, bench.id, routineOnly = true)?.scope)
        // Launch restore's latest exercise is still the Free Lift row
        assertEquals(40.0, engine.getLatestExercisePref(alex.id)?.weightLb)
        // The attachment memory is read on its own
        assertEquals("BAR", engine.getExercisePref(alex.id, bench.id, P.SCOPE_ATTACHMENT)?.accessory)
    }

    @Test
    fun `latest exercise pref skips newer routine rows carried over from earlier builds`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val bench = state.exercises[0]
        val row = state.exercises[1]
        val path = tempDir.resolve("swonal_test.db").toFile().absolutePath
        db.close()
        // The routine row (Bench, rep goal 10) is newer than the Free Lift row (Row)
        androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(path).let { c ->
            try {
                c.execSQL(
                    """
                    CREATE TABLE exercise_prefs (
                        user_id TEXT NOT NULL, exercise_id TEXT NOT NULL, weight_lb REAL NOT NULL,
                        mode TEXT NOT NULL DEFAULT 'standard', modifier_pct INTEGER NOT NULL DEFAULT 0,
                        accessory TEXT NOT NULL DEFAULT 'HANDLES', last_reps INTEGER, last_target_reps INTEGER,
                        updated_at TEXT NOT NULL, updated_at_ms INTEGER NOT NULL, PRIMARY KEY(user_id, exercise_id)
                    );
                    """.trimIndent()
                )
                c.execSQL("INSERT INTO exercise_prefs VALUES ('${alex.id}', '${row.id}', 35.0, 'standard', 0, 'ROPE', 8, NULL, 'x', 1);")
                c.execSQL("INSERT INTO exercise_prefs VALUES ('${alex.id}', '${bench.id}', 60.0, 'standard', 0, 'BAR', 9, 10, 'x', 2);")
            } finally {
                c.close()
            }
        }
        db = SwonalDatabase(path)
        engine = LocalWorkoutEngine(db = db)
        val latest = engine.getLatestExercisePref(alex.id)
        assertEquals(row.id, latest?.exerciseId)
        assertEquals(35.0, latest?.weightLb)
    }

    @Test
    fun `completing an old session never clears a newer active session`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val alex = engine.listUsers()[0]
        val old = engine.createSession(alex.id, templateId = null)
        // A routine start creates its session while the old one is still being completed.
        val newer = engine.createSession(alex.id, templateId = null)
        assertNotNull(engine.completeSession(old.id)?.completedAt)
        assertEquals(newer.id, engine.getSessionState().activeSessionId)

        // Leaving a session clears it only while it is the active one.
        engine.clearActiveSessionIf(old.id)
        assertEquals(newer.id, engine.getSessionState().activeSessionId)
        engine.clearActiveSessionIf(newer.id)
        assertNull(engine.getSessionState().activeSessionId)
        // Completing it afterwards still records it.
        assertNotNull(engine.completeSession(newer.id)?.completedAt)
    }

    @Test
    fun `completing a deleted workout runs no completion event or hook and drops it as active`() = runBlocking {
        val events = mutableListOf<String>()
        val hooks = mutableListOf<String>()
        val dropped = mutableListOf<String>()
        val hooked = LocalWorkoutEngine(
            db = db,
            onSessionEvent = { type, _ -> events += type },
            onSessionCompletedHook = { session, _ -> hooks += session.id },
            onActiveSessionDropped = { dropped += it }
        )
        hooked.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true)
        val alex = hooked.listUsers()[0]
        fun delete(id: String) = runBlocking {
            db.withDb { c -> c.prepare("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = ?").useStmt { s -> s.bindText(1, id); s.step() } }
        }

        // Unfinished, then deleted while still the active workout.
        val open = hooked.createSession(alex.id, templateId = null)
        delete(open.id)
        assertNull(hooked.completeSession(open.id))
        assertNull(hooked.getSessionState().activeSessionId)

        // Already finished, then deleted: completing it again isn't a success either.
        val done = hooked.createSession(alex.id, templateId = null)
        assertNotNull(hooked.completeSession(done.id)?.completedAt)
        events.clear()
        hooks.clear()
        hooked.setActiveSession(done.id)
        delete(done.id)
        assertNull(hooked.completeSession(done.id))
        assertNull(hooked.getSessionState().activeSessionId)

        // Deleted but not the active one: the active workout and its set are left alone.
        val other = hooked.createSession(alex.id, templateId = null)
        val current = hooked.createSession(alex.id, templateId = null)
        hooked.setActiveSession(current.id)
        delete(other.id)
        assertNull(hooked.completeSession(other.id))
        assertEquals(current.id, hooked.getSessionState().activeSessionId)

        assertEquals(emptyList<String>(), events)
        assertEquals(emptyList<String>(), hooks)
        // Only the two that were active end their set (held reps, rep prompt).
        assertEquals(listOf(open.id, done.id), dropped)
    }

    @Test
    fun `a session put back keeps a Skip Rest made while it was taken`() {
        engine.setActiveSession("s", "ex-1")
        engine.startRestTimerSeconds(60)
        val taken = engine.takeActiveSessionIf("s")!!
        // Skip Rest while the session is out: the timer was already cleared, so this writes null over null.
        engine.setRestTimer(null)
        engine.restoreActiveSession(taken)
        val state = engine.getSessionState()
        assertEquals("s", state.activeSessionId)
        assertEquals("ex-1", state.activeExerciseId)
        assertNull(state.restTimerEndsAt, "the put-back brought back the rest timer the lifter skipped")
    }

    @Test
    fun `a session put back gets its rest timer back when nobody touched it`() {
        engine.setActiveSession("s", "ex-1")
        val endsAt = engine.startRestTimerSeconds(60).restTimerEndsAt
        val taken = engine.takeActiveSessionIf("s")!!
        assertNull(engine.getSessionState().restTimerEndsAt)
        engine.restoreActiveSession(taken)
        assertEquals("s", engine.getSessionState().activeSessionId)
        assertEquals(endsAt, engine.getSessionState().restTimerEndsAt)
    }

    @Test
    fun `a slow session-state update cannot publish over a newer one`() {
        // Update A (e.g. an old session's completion) pauses between its change and its publication;
        // update B (e.g. a new routine's session) comes in meanwhile. The flow must end on B.
        val aPaused = java.util.concurrent.CountDownLatch(1)
        val releaseA = java.util.concurrent.CountDownLatch(1)
        val pauseOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        engine.beforeSessionStatePublishForTest = {
            if (pauseOnce.compareAndSet(true, false)) {
                aPaused.countDown()
                releaseA.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val a = Thread { engine.setRestTimer(1_000L) }.apply { start() }
        assertTrue(aPaused.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val b = Thread { engine.setRestTimer(2_000L) }.apply { start() }
        Thread.sleep(100) // give B the chance to overtake A, if it can
        releaseA.countDown()
        a.join(5_000)
        b.join(5_000)
        engine.beforeSessionStatePublishForTest = null
        assertEquals(2_000L, engine.getSessionState().restTimerEndsAt)
        assertEquals(engine.getSessionState(), engine.sessionStateFlow.value)
    }

    @Test
    fun `auto-adjust weights preference is per lifter and defaults off`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val taylor = state.users[1]
        assertFalse(engine.getAutoAdjustWeights(alex.id))
        assertFalse(engine.getAutoAdjustWeights(taylor.id))

        engine.setAutoAdjustWeights(alex.id, true)
        assertTrue(engine.getAutoAdjustWeights(alex.id))
        assertFalse(engine.getAutoAdjustWeights(taylor.id))

        engine.setAutoAdjustWeights(alex.id, false)
        assertFalse(engine.getAutoAdjustWeights(alex.id))
    }

    @Test
    fun `a remote log saves the set and returns the rotation due without rotating, weighting or resetting`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val taylor = state.users[1]
        val bench = state.exercises.first { it.name == "Bench Press" }
        engine.setPartnerMode(true, listOf(alex.id, taylor.id))
        val session = engine.createSession(alex.id, templateId = null)

        // Taylor's own set (at Taylor's 135 lb Bench PR, which her live sets now give), logged while
        // Alex is up: no rotation is due.
        val other = engine.logSet(
            sessionId = session.id, userId = taylor.id, exerciseId = bench.id, setNumber = 1,
            weightLb = 135.0, repsCompleted = 5, remote = true
        )
        assertNull(other.partnerRotation)

        // Alex's set: Taylor is next, at 85% of Taylor's 135 lb Bench PR. Nothing changes here.
        val res = engine.logSet(
            sessionId = session.id, userId = alex.id, exerciseId = bench.id, setNumber = 1,
            weightLb = 85.0, repsCompleted = 8, remote = true
        )
        assertEquals(taylor.id, res.partnerRotation?.rotatedToUserId)
        assertEquals(115.0, res.partnerRotation!!.targetWeightLb, 0.01)
        assertEquals(alex.id, engine.getSessionState().activeUserId)
        assertEquals(0, engine.getSessionState().activePartnerIndex)
        assertTrue(daemonWeights.isEmpty())
        assertEquals(0, repsResetCount)
        assertEquals(2, engine.listSessions(alex.id).first { it.id == session.id }.setLogs.size)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a sync tombstone for either partner ends Work In before the next set`(deleteActive: Boolean) = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAppState(true)
        val (active, partner) = initial.users
        engine.setPartnerMode(true, listOf(active.id, partner.id))
        val deleted = if (deleteActive) active else partner
        val survivor = if (deleteActive) partner else active
        val record = db.exportRestoreBundle().users.single { it.id == deleted.id }
        val revision = record.updatedAtMs + 1
        db.applyPulledSync(SyncPullResponse(users = listOf(record.copy(updatedAtMs = revision, deletedAtMs = revision))))
        val state = engine.getAppState(true).sessionState
        assertFalse(state.partnerModeEnabled)
        assertTrue(state.partnerUserIds.isEmpty())
        assertEquals(survivor.id, state.activeUserId)
        val session = engine.createSession(survivor.id)
        val result = engine.logSet(session.id, survivor.id, initial.exercises.first().id, 1, weightLb = 50.0, repsCompleted = 5)
        assertNull(result.partnerRotation)
        assertTrue(daemonWeights.isEmpty())
    }

    @Test
    fun `deletion during a local set save ends the outgoing set without loading the fallback lifter`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val (first, partner) = state.users
        val session = engine.createSession(first.id)
        engine.setPartnerMode(true, listOf(first.id, partner.id))
        engine.beforeWorkInRotationForTest = { assertTrue(engine.deleteUser(first.id)) }
        val result = engine.logSet(session.id, first.id, state.exercises.first().id, 1, weightLb = 50.0, repsCompleted = 5)
        assertNull(result.partnerRotation)
        assertEquals(partner.id, engine.getSessionState().activeUserId)
        assertEquals(1, repsResetCount)
        assertTrue(daemonWeights.isEmpty())
    }

    @Test
    fun `deleting the outgoing lifter during the weight lookup cancels the surviving partner's load`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val (first, partner) = state.users
        val session = engine.createSession(first.id)
        engine.setPartnerMode(true, listOf(first.id, partner.id))
        engine.beforeWorkInPartnerWeightForTest = { assertTrue(engine.deleteUser(first.id)) }
        engine.logSet(session.id, first.id, state.exercises.first().id, 1, weightLb = 50.0, repsCompleted = 5)
        assertEquals(partner.id, engine.getSessionState().activeUserId)
        assertFalse(engine.getSessionState().partnerModeEnabled)
        assertTrue(daemonWeights.isEmpty())
    }

    @Test
    fun `a lifter picked while a Work-In set saves keeps their turn, with no weight or rep reset`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val (alex, taylor) = state.users
        val bench = state.exercises.first { it.name == "Bench Press" }
        val session = engine.createSession(alex.id, templateId = null)
        engine.setPartnerMode(true, listOf(alex.id, taylor.id))
        val lifterWeights = mutableListOf<String>()
        engine = LocalWorkoutEngine(
            db = db,
            daemonSetWeight = { w, p, m -> daemonWeights += Triple(w, p, m) },
            daemonResetReps = { repsResetCount++ },
            daemonSetLifterWeight = { id, _, _, _, _ -> lifterWeights += id }
        )
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        // Not a partner.
        val cal = engine.createUser("Cal")

        for (picked in listOf(taylor, cal)) {
            engine.activateUser(alex)
            engine.setActiveSession(session.id, null)
            engine.setPartnerMode(true, listOf(alex.id, taylor.id))
            var hookRan = false
            // The pick lands after the set is saved, before the rotation is decided.
            engine.beforeWorkInRotationForTest = {
                hookRan = true
                engine.activateUser(picked)
                engine.persistCurrentActiveUser()
            }
            val res = engine.logSet(
                sessionId = session.id, userId = alex.id, exerciseId = bench.id, setNumber = 1,
                weightLb = 85.0, repsCompleted = 8
            )
            assertTrue(hookRan)
            assertNull(res.partnerRotation, picked.name)
            assertEquals(picked.id, engine.getSessionState().activeUserId, picked.name)
            assertEquals(picked.id, db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID), picked.name)
        }
        assertTrue(lifterWeights.isEmpty())
        assertTrue(daemonWeights.isEmpty())
        assertEquals(0, repsResetCount)

        // Re-enable Work In after Cal's switch, then log without an intervening pick.
        engine.beforeWorkInRotationForTest = null
        engine.activateUser(alex)
        engine.setPartnerMode(true, listOf(alex.id, taylor.id))
        val res = engine.logSet(
            sessionId = session.id, userId = alex.id, exerciseId = bench.id, setNumber = 2,
            weightLb = 85.0, repsCompleted = 8
        )
        assertEquals(taylor.id, res.partnerRotation?.rotatedToUserId)
        assertEquals(taylor.id, engine.getSessionState().activeUserId)
        assertEquals(listOf(taylor.id), lifterWeights)
        assertEquals(1, repsResetCount)
    }

    @Test
    fun `a lifter saved late doesn't overwrite a newer remote start's lifter`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val (alex, taylor) = engine.getAppState(daemonConnected = true).users
        val pa = engine.prepareSession(alex.id)
        val pb = engine.prepareSession(taylor.id)
        engine.activatePreparedSession(pa)
        engine.activatePreparedSession(pb)
        // The saves finish in the opposite order to the activations.
        engine.persistActiveUser(pb)
        engine.persistActiveUser(pa)

        assertEquals(taylor.id, engine.getSessionState().activeUserId)
        assertEquals(taylor.id, db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))
        val relaunched = LocalWorkoutEngine(db = db)
        relaunched.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        assertEquals(taylor.id, relaunched.getSessionState().activeUserId)
    }

    @Test
    fun `a switch's late save doesn't overwrite a remote start's lifter made after it`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val (alex, taylor) = engine.getAppState(daemonConnected = true).users
        val pb = engine.prepareSession(taylor.id)
        engine.activateUser(alex) // the switch
        engine.activatePreparedSession(pb) // a remote start lands before the switch saves
        engine.persistActiveUser(pb)
        engine.persistCurrentActiveUser() // the switch's save, finishing last

        assertEquals(taylor.id, engine.getSessionState().activeUserId)
        assertEquals(taylor.id, db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))
    }

    @Test
    fun `a Free Lift Work-In partner's remembered weight comes before their PR, and only when asked for`() = runBlocking {
        engine.initialize(loadBundledSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val state = engine.getAppState(daemonConnected = true)
        val alex = state.users[0]
        val taylor = state.users[1]
        val bench = state.exercises.first { it.name == "Bench Press" }
        engine.setPartnerMode(true, listOf(alex.id, taylor.id))
        val session = engine.createSession(alex.id, templateId = null)
        val asked = mutableListOf<Pair<String, String>>()

        // The kiosk's Free Lift log hands in Taylor's remembered weight: it wins over 85% of the 135 lb PR
        val freeLift = engine.logSet(
            sessionId = session.id, userId = alex.id, exerciseId = bench.id, setNumber = 1,
            weightLb = 85.0, repsCompleted = 8,
            rememberedPartnerWeightLb = { uid, exId -> asked += uid to exId; 95.0 }
        )
        assertEquals(listOf(taylor.id to bench.id), asked)
        assertEquals(95.0, freeLift.partnerRotation!!.targetWeightLb, 0.01)
        assertEquals(95.0, daemonWeights.last().first, 0.01)

        // Nothing remembered: the PR-based target, as before. Taylor's set is at her 135 lb PR, so her
        // live sets (which the PR comes from once she has any) still give it.
        val noMemory = engine.logSet(
            sessionId = session.id, userId = taylor.id, exerciseId = bench.id, setNumber = 2,
            weightLb = 135.0, repsCompleted = 8,
            rememberedPartnerWeightLb = { _, _ -> null }
        )
        assertEquals(alex.id, noMemory.partnerRotation!!.rotatedToUserId)

        // Not asked for (a routine step, the remote path): the provider is never consulted
        val routine = engine.logSet(
            sessionId = session.id, userId = alex.id, exerciseId = bench.id, setNumber = 3,
            weightLb = 85.0, repsCompleted = 8
        )
        assertEquals(115.0, routine.partnerRotation!!.targetWeightLb, 0.01)
    }
}
