package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.RestTimerPrefs
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files

/** The per-profile Rest Timer / Default Rest settings: saved, shown, and used when the kiosk logs a set. */
class RestTimerSettingsRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    @BeforeEach
    fun setUp() {
        // The daemon's HTTP routes (weight, reps reset, attachment) all just answer OK.
        mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        val prefs = SwonalPreferences(testContext(Files.createTempDirectory("swonal-rest-timer-test-").toFile()))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
    }

    @Test
    fun `settings show at once, are saved per profile, and read back on a refresh`() {
        assertEquals(RestTimerPrefs(), repo.uiStateFlow.value.restTimerPrefs, "On, 60 s before anything is set")

        repo.setRestTimerEnabled(false)
        repo.setDefaultRestSec(45)
        assertEquals(RestTimerPrefs(enabled = false, defaultSec = 45), repo.uiStateFlow.value.restTimerPrefs)
        awaitTrue("both choices saved") {
            runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") } == RestTimerPrefs(false, 45)
        }

        // Out of range is clamped; a refresh shows what is stored.
        repo.setDefaultRestSec(5000)
        awaitTrue("clamped default saved") {
            runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") } == RestTimerPrefs(false, 600)
        }
        runBlocking {
            repo.localEngine.setRestTimerEnabled("u-alex", true)
            repo.localEngine.setDefaultRestSec("u-alex", 30)
            repo.refreshAppState()
        }
        assertEquals(RestTimerPrefs(true, 30), repo.uiStateFlow.value.restTimerPrefs)
    }

    @Test
    fun `changing one setting saves only that one, even before the other was read`() {
        // Stored without the kiosk having read them: it still shows On, 60 s.
        runBlocking {
            repo.localEngine.setRestTimerEnabled("u-alex", false)
            repo.localEngine.setDefaultRestSec("u-alex", 90)
        }
        assertEquals(RestTimerPrefs(), repo.uiStateFlow.value.restTimerPrefs)

        repo.setDefaultRestSec(45)
        awaitTrue("default saved") { stored().defaultSec == 45 }
        Thread.sleep(200) // the save is done
        assertEquals(RestTimerPrefs(enabled = false, defaultSec = 45), stored(), "the timer stays Off")
        // A refresh shows the stored Off with the new default.
        runBlocking { repo.refreshAppState() }
        assertEquals(RestTimerPrefs(enabled = false, defaultSec = 45), repo.uiStateFlow.value.restTimerPrefs)

        // The other way: the default changes behind the kiosk's back, then the lifter turns it On.
        runBlocking { repo.localEngine.setDefaultRestSec("u-alex", 120) }
        repo.setRestTimerEnabled(true)
        awaitTrue("On saved") { stored().enabled }
        Thread.sleep(200)
        assertEquals(RestTimerPrefs(enabled = true, defaultSec = 120), stored(), "the default stays 120")
        // A refresh while nothing is saving shows the stored default, keeping the On just chosen.
        runBlocking { repo.refreshAppState() }
        assertEquals(RestTimerPrefs(enabled = true, defaultSec = 120), repo.uiStateFlow.value.restTimerPrefs)
    }

    @Test
    fun `a refresh that can't read the settings keeps what is shown, and a save then writes only its own`() {
        repo.setRestTimerEnabled(false)
        repo.setDefaultRestSec(45)
        repo.setAutoCompleteTimerSec(10)
        awaitTrue("both saved") { stored() == RestTimerPrefs(false, 45) }
        awaitTrue("Auto-Complete saved") { runBlocking { repo.localEngine.getAutoCompleteTimerSec("u-alex") } == 10 }
        Thread.sleep(200)
        runBlocking { repo.refreshAppState() }
        assertEquals(RestTimerPrefs(false, 45), repo.uiStateFlow.value.restTimerPrefs)

        renameSettingsTable("app_settings", "app_settings_away")
        try {
            runBlocking { repo.refreshAppState() }
            // The refresh ran with its settings reads failing: the Auto-Complete row, read just
            // before, falls back to Off (its own rule) ...
            assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
            // ... while the rest timer is not reset to On / 60 s: what was shown stays.
            assertEquals(RestTimerPrefs(false, 45), repo.uiStateFlow.value.restTimerPrefs)
        } finally {
            renameSettingsTable("app_settings_away", "app_settings")
        }
        // Readable again: unchanged, and a change of one leaves the other.
        repo.setDefaultRestSec(30)
        awaitTrue("default saved") { stored().defaultSec == 30 }
        Thread.sleep(200)
        assertEquals(RestTimerPrefs(false, 30), stored())
    }

    @Test
    fun `a Default Rest picked for a profile that is no longer active is not saved`() {
        val sam = runBlocking { repo.localEngine.createUser("Sam") }
        runBlocking { repo.refreshAppState() }

        // The picker opened for Alex; Sam became active (a Companion switch) before the choice.
        repo.switchUser(sam.id)
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == sam.id }
        assertFalse(repo.setDefaultRestSec(30, forUserId = "u-alex"), "refused")
        Thread.sleep(200)
        assertEquals(RestTimerPrefs(), runBlocking { repo.localEngine.getRestTimerPrefs(sam.id) }, "Sam's stays as stored")
        assertEquals(RestTimerPrefs(), stored(), "Alex's too")
        assertEquals(RestTimerPrefs(), repo.uiStateFlow.value.restTimerPrefs, "and Sam's shown one")

        // Opened for the active lifter: saved.
        assertTrue(repo.setDefaultRestSec(30, forUserId = sam.id))
        awaitTrue("Sam's saved") { runBlocking { repo.localEngine.getRestTimerPrefs(sam.id) }.defaultSec == 30 }
        assertEquals(RestTimerPrefs(), stored(), "Alex's unchanged")
    }

    @Test
    fun `a refresh keeps the setting of a profile made after it took its list`() {
        val alexOnly = repo.uiStateFlow.value.users
        val sam = runBlocking { repo.localEngine.createUser("Sam") }
        runBlocking { repo.refreshAppState() }
        repo.switchUser(sam.id)
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == sam.id }
        repo.setDefaultRestSec(40)
        awaitTrue("Sam's saved") { runBlocking { repo.localEngine.getRestTimerPrefs(sam.id) }.defaultSec == 40 }
        Thread.sleep(200)

        // A refresh that read the profiles before Sam existed finishes now.
        runBlocking { repo.refreshRestTimerSettings(alexOnly) }
        assertEquals(RestTimerPrefs(defaultSec = 40), repo.uiStateFlow.value.restTimerPrefs, "Sam's 40 s still shown")
    }

    @Test
    fun `Free Lift rests for the Default Rest, a routine block for its own, and Off starts none`() {
        val bench = repo.uiStateFlow.value.exercises.first { it.id == "ex-bench" }
        repo.setDefaultRestSec(25)
        awaitTrue("default saved") { runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.defaultSec == 25 }

        repo.selectFreeExercise(bench)
        awaitTrue("free lift on bench") { repo.uiStateFlow.value.activeExercise?.id == "ex-bench" }
        assertRestAfterLogging(25, "Free Lift uses the Default Rest (was a fixed 60 s)")

        repo.setRestTimerEnabled(false)
        awaitTrue("Off saved") { !runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.enabled }
        assertRestAfterLogging(0, "Off: no rest after a Free Lift set")

        repo.setRestTimerEnabled(true)
        awaitTrue("On saved") { runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.enabled }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-rest", userId = "u-alex", name = "Rest",
                blocks = listOf(
                    WorkoutBlock(restSeconds = 75, items = listOf(WorkoutBlockItem("ex-bench", sets = 2, targetReps = 8, targetWeightLb = 50.0)))
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.size == 2 }
        assertRestAfterLogging(75, "the block's own rest wins over the 25 s default")

        repo.setRestTimerEnabled(false)
        awaitTrue("Off saved") { !runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }.enabled }
        assertRestAfterLogging(0, "Off: no rest in a routine either")
    }

    /**
     * Clears any rest, logs the shown set, and checks the rest it started: [expectedSec] from some
     * moment while the set was being logged (0 = no rest).
     */
    private fun assertRestAfterLogging(expectedSec: Int, message: String) {
        repo.localEngine.setRestTimer(null)
        val before = System.currentTimeMillis()
        val setsBefore = storedSets()
        repo.logCompletedSet(6)
        awaitTrue("set logged") { storedSets() > setsBefore }
        // The rest (if any) starts in the same engine call that saved the set, just after it.
        Thread.sleep(200)
        val after = System.currentTimeMillis()
        val endsAt = repo.localEngine.getSessionState().restTimerEndsAt
        if (expectedSec == 0) {
            assertNull(endsAt, message)
            return
        }
        assertNotNull(endsAt, message)
        assertTrue(endsAt!! - expectedSec * 1000L in before..after, "$message (ends ${endsAt - before} ms after logging began)")
    }

    private fun stored(): RestTimerPrefs = runBlocking { repo.localEngine.getRestTimerPrefs("u-alex") }

    private fun renameSettingsTable(from: String, to: String) = runBlocking {
        repo.localEngine.db.withDb { c -> c.execSQL("ALTER TABLE $from RENAME TO $to") }
    }

    private fun storedSets(): Int =
        runBlocking { repo.localEngine.db.getRecentSetLogsForExercise("u-alex", "ex-bench", 100).size }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private class InMemorySharedPreferences : SharedPreferences {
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
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: java.io.File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): java.io.File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        val SEED = """
            {
              "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }
}
