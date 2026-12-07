package com.swonal.kiosk.sync

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.StoredTemplateSyncRecord
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.SyncPushRequest
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.countDirtySyncRows
import com.swonal.kiosk.db.markPushedClean
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SyncMode
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Exercises real SQLite outbox/merge behavior with the existing sync HTTP boundary. */
class CloudSyncRejectedRoutinesTest {
    private data class Status(val connected: Boolean, val pending: Int, val error: String?)
    private data class Fixture(
        val db: SwonalDatabase,
        val manager: CloudSyncManager,
        val statuses: List<Status>,
        val dbPath: String,
        val managerFor: (SwonalDatabase) -> CloudSyncManager
    )

    // Isolated HTTP fixture: no network, live user DB, or physical controller.
    private fun withPeer(respond: (Request) -> String, fileBacked: Boolean = false, check: suspend (Fixture) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("swonal-rejected-routines-").toFile()
        val memory = MemoryPrefs()
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memory
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(ctx).apply {
            syncMode = SyncMode.SERVER_SYNC
            syncServerUrl = "http://sync.test"
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            // Protocol discovery must not consume a scenario's pull cursor or failure injection.
            val response = if (request.url.encodedPath == "/api/health")
                """{"status":"ok","syncProtocolVersion":1}""" else respond(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody()).build()
        }.build()
        val dbPath = if (fileBacked) File(dir, "swonal.db").absolutePath else ":memory:"
        val db = SwonalDatabase(dbPath, PlaintextTestCipher)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val statuses = mutableListOf<Status>()
        fun managerFor(database: SwonalDatabase) = CloudSyncManager(
            database, LocalWorkoutEngine(database), prefs, scope, httpClientOverride = client,
            onStatusUpdate = { connected, pending, _, error -> statuses += Status(connected, pending, error) }
        )
        val manager = managerFor(db)
        try {
            db.setSetting(LocalWorkoutEngine.SETTING_INITIAL_SERVER_IMPORT_DONE, "true")
            check(Fixture(db, manager, statuses, dbPath, ::managerFor))
        } finally {
            manager.stop()
            scope.cancel()
            db.close()
            dir.deleteRecursively()
        }
    }

    private fun Request.pushed(): SyncPushRequest {
        val buffer = Buffer()
        body!!.writeTo(buffer)
        return SwonalJson.decodeFromString(SyncPushRequest.serializer(), buffer.readUtf8())
    }

    private fun pull(templates: List<StoredTemplateSyncRecord> = emptyList()): String =
        SwonalJson.encodeToString(SyncPullResponse(serverTimeMs = 42, templates = templates))

    private fun blocks(exerciseId: String) = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(exerciseId))))

    @Test
    fun `mixed acceptance keeps rejected routine and actionable reason then retries only the repaired routine once`() {
        var reject = true
        var echo = emptyList<StoredTemplateSyncRecord>()
        val attempts = mutableListOf<List<String>>()
        withPeer({ request ->
            if (request.url.encodedPath.endsWith("/push")) {
                val sent = request.pushed()
                if (sent.templates.isNotEmpty()) attempts += sent.templates.map { it.id }.sorted()
                echo = sent.templates.map {
                    if (reject && it.id == "bad") it.copy(name = "Old server copy", updatedAtMs = it.updatedAtMs + 60_000)
                    else it
                }
                if (reject) {
                    """{"ok":true,"acceptedCounts":{"templates":1},"rejectedTemplates":[{"id":"bad","name":"Needs repair","unknownExerciseIds":["missing-exercise"]}]}"""
                } else """{"ok":true,"rejectedTemplates":[]}"""
            } else pull(echo)
        }) { (db, manager, statuses) ->
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Known movement", "Chest")
            db.createTemplate(user.id, "Valid", null, blocks(exercise.id), idOverride = "good")
            db.createTemplate(user.id, "Needs repair", null, blocks("missing-exercise"), idOverride = "bad")

            assertTrue(manager.syncNow().isFailure)
            assertEquals(listOf("bad"), db.collectSyncPushRequest().templates.map { it.id })
            assertEquals("Needs repair", db.getTemplateById("bad")?.name, "pull must not replace the rejected local routine")
            assertEquals("missing-exercise", db.getTemplateById("bad")?.blocks?.single()?.items?.single()?.exerciseId)
            val status = statuses.last()
            assertTrue(status.connected, "a rejected routine does not mean the server is unreachable")
            assertEquals(1, status.pending)
            assertTrue(status.error.orEmpty().contains("Needs repair"))
            assertTrue(status.error.orEmpty().contains("missing-exercise"))
            assertTrue(status.error.orEmpty().contains("edit", ignoreCase = true))

            db.updateTemplate("bad", blocks = blocks(exercise.id))
            reject = false
            manager.syncNow().getOrThrow()
            assertEquals(0, db.countDirtySyncRows())
            assertEquals(exercise.id, db.getTemplateById("bad")?.blocks?.single()?.items?.single()?.exerciseId)
            assertNull(statuses.last().error)
            manager.syncNow().getOrThrow()
            assertEquals(listOf(listOf("bad", "good"), listOf("bad")), attempts)
        }
    }

    @Test
    fun `legacy partial or absent template counts preserve every uncertain routine through pull`() {
        for (ack in listOf("""{"ok":true,"acceptedCounts":{"templates":1}}""", """{"ok":true}""")) {
            var echo = emptyList<StoredTemplateSyncRecord>()
            withPeer({ request ->
                if (request.url.encodedPath.endsWith("/push")) {
                    echo = request.pushed().templates.map { it.copy(name = "Server copy", updatedAtMs = it.updatedAtMs + 60_000) }
                    ack
                } else pull(echo)
            }) { (db, manager, statuses) ->
                val user = db.createUser("Lifter")
                db.createTemplate(user.id, "One", null, emptyList(), idOverride = "one")
                db.createTemplate(user.id, "Two", null, emptyList(), idOverride = "two")
                assertTrue(manager.syncNow().isFailure)
                assertEquals(setOf("one", "two"), db.collectSyncPushRequest().templates.map { it.id }.toSet())
                assertEquals("One", db.getTemplateById("one")?.name)
                assertEquals("Two", db.getTemplateById("two")?.name)
                assertTrue(statuses.last().error.orEmpty().contains("acknowledge", ignoreCase = true))
            }
        }
    }

    @Test
    fun `legacy full count acknowledges the batch and an explicit empty rejection list takes precedence over write counts`() {
        for (ack in listOf(
            """{"ok":true,"acceptedCounts":{"templates":1}}""",
            """{"ok":true,"acceptedCounts":{"templates":0},"rejectedTemplates":[]}"""
        )) {
            withPeer({ request -> if (request.url.encodedPath.endsWith("/push")) ack else pull() }) { (db, manager, _) ->
                val user = db.createUser("Lifter")
                db.createTemplate(user.id, "Routine", null, emptyList())
                manager.syncNow().getOrThrow()
                assertEquals(0, db.countDirtySyncRows())
            }
        }
    }

    @Test
    fun `id-only rejection uses the sent routine name and remains pending`() {
        withPeer({ request ->
            if (request.url.encodedPath.endsWith("/push")) """{"ok":true,"rejectedTemplates":[{"id":"routine"}]}"""
            else pull()
        }) { (db, manager, statuses) ->
            val user = db.createUser("Lifter")
            db.createTemplate(user.id, "Local routine", null, emptyList(), idOverride = "routine")
            assertTrue(manager.syncNow().isFailure)
            assertEquals(listOf("routine"), db.collectSyncPushRequest().templates.map { it.id })
            assertTrue(statuses.last().error.orEmpty().contains("Local routine"))
        }
    }

    @Test
    fun `history capability retry does not resend a rejected routine or clear its warning`() {
        val attempts = mutableListOf<SyncPushRequest>()
        withPeer({ request ->
            if (request.url.encodedPath.endsWith("/push")) {
                attempts += request.pushed()
                if (attempts.size == 1) {
                    """{"ok":true,"historyEditSync":true,"rejectedTemplates":[{"id":"routine","unknownExerciseIds":["missing"]}]}"""
                } else """{"ok":true,"historyEditSync":true,"rejectedTemplates":[]}"""
            } else pull()
        }) { (db, manager, statuses) ->
            val user = db.createUser("Lifter")
            db.createTemplate(user.id, "Needs repair", null, blocks("missing"), idOverride = "routine")
            val session = db.createSession(user.id, null)
            // A previously synced deletion is replayed on the first edit-aware server response.
            db.withTx { c ->
                c.prepare("UPDATE workout_sessions SET deleted_at_ms = 1, dirty_sync = 0 WHERE id = ?").useStmt { s ->
                    s.bindText(1, session.id)
                    s.step()
                }
            }
            assertTrue(manager.syncNow().isFailure)
            assertEquals(2, attempts.size)
            assertEquals(listOf("routine"), attempts[0].templates.map { it.id })
            assertTrue(attempts[1].templates.isEmpty(), "only the newly marked history edit should be retried in this pass")
            assertEquals(listOf(session.id), attempts[1].sessions.map { it.id })
            assertEquals(listOf("routine"), db.collectSyncPushRequest().templates.map { it.id })
            assertTrue(statuses.last().error.orEmpty().contains("Needs repair"))
        }
    }

    @Test
    fun `a declined push acknowledges nothing`() {
        withPeer({ request ->
            if (request.url.encodedPath.endsWith("/push")) """{"ok":false,"rejectedTemplates":[]}""" else pull()
        }) { (db, manager, _) ->
            val user = db.createUser("Lifter")
            db.createTemplate(user.id, "Routine", null, emptyList())
            assertTrue(manager.syncNow().isFailure)
            assertEquals(2, db.countDirtySyncRows())
        }
    }

    @Test
    fun `concurrent routine edit survives accepted older revision and newer server echo then is sent next cycle`() {
        lateinit var local: SwonalDatabase
        var editDuringPush = true
        var echo = emptyList<StoredTemplateSyncRecord>()
        val attempts = mutableListOf<String>()
        withPeer({ request ->
            if (request.url.encodedPath.endsWith("/push")) {
                val sent = request.pushed()
                attempts += sent.templates.map { it.name }
                echo = sent.templates.map { it.copy(updatedAtMs = it.updatedAtMs + 60_000) }
                if (editDuringPush) {
                    editDuringPush = false
                    runBlocking { local.updateTemplate("routine", name = "Edited while sending") }
                }
                """{"ok":true,"rejectedTemplates":[]}"""
            } else pull(echo)
        }) { (db, manager, _) ->
            local = db
            val user = db.createUser("Lifter")
            db.createTemplate(user.id, "Sent version", null, emptyList(), idOverride = "routine")
            // Deterministic clock rollback: a later local edit must still have a newer revision.
            db.withTx { c ->
                c.prepare("UPDATE workout_templates SET updated_at_ms = ? WHERE id = 'routine'").useStmt { s ->
                    s.bindLong(1, System.currentTimeMillis() + 60_000)
                    s.step()
                }
            }
            manager.syncNow().getOrThrow()
            assertEquals("Edited while sending", db.getTemplateById("routine")?.name)
            assertEquals(listOf("routine"), db.collectSyncPushRequest().templates.map { it.id })
            manager.syncNow().getOrThrow()
            assertEquals(0, db.countDirtySyncRows())
            assertEquals(listOf("Sent version", "Edited while sending"), attempts)
        }
    }

    @Test
    fun `a newer server routine skipped while local is dirty is reconciled after a no-op acknowledgement`() {
        lateinit var local: SwonalDatabase
        val sentRevision = System.currentTimeMillis() + 60_000
        val serverCursor = sentRevision + 200
        var serverRoutine: StoredTemplateSyncRecord? = null
        var firstPush = true
        val pulledSince = mutableListOf<Long>()
        val sentNames = mutableListOf<String>()
        withPeer({ request ->
            if (request.url.encodedPath.endsWith("/push")) {
                val sent = request.pushed()
                sentNames += sent.templates.map { it.name }
                if (firstPush) {
                    firstPush = false
                    // The first revision is accepted, then another peer changes it on the server.
                    serverRoutine = sent.templates.single().copy(name = "Newer server routine", updatedAtMs = sentRevision + 100)
                    runBlocking { local.updateTemplate("routine", name = "Edited while sending") }
                    """{"ok":true,"acceptedCounts":{"templates":1},"rejectedTemplates":[]}"""
                } else {
                    // The next local revision is older than the server's, so LWW writes nothing.
                    """{"ok":true,"acceptedCounts":{"templates":0},"rejectedTemplates":[]}"""
                }
            } else {
                val since = request.url.queryParameter("since")?.toLongOrNull() ?: 0L
                pulledSince += since
                val visible = listOfNotNull(serverRoutine).filter { it.updatedAtMs > since }
                SwonalJson.encodeToString(SyncPullResponse(serverTimeMs = serverCursor, templates = visible))
            }
        }) { (db, manager, _) ->
            local = db
            val user = db.createUser("Lifter")
            db.createTemplate(user.id, "Sent version", null, emptyList(), idOverride = "routine")
            db.withTx { c ->
                c.prepare("UPDATE workout_templates SET updated_at_ms = ? WHERE id = 'routine'").useStmt { s ->
                    s.bindLong(1, sentRevision)
                    s.step()
                }
            }
            db.setSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS, (sentRevision - 1).toString())

            manager.syncNow().getOrThrow()
            assertEquals("Edited while sending", db.getTemplateById("routine")?.name)
            assertEquals(listOf("routine"), db.collectSyncPushRequest().templates.map { it.id })
            assertEquals(serverCursor.toString(), db.getSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS))

            manager.syncNow().getOrThrow()
            assertEquals("Newer server routine", db.getTemplateById("routine")?.name, "acknowledged no-op must reconcile the server copy skipped by the preceding pull")
            assertEquals(0, db.countDirtySyncRows())
            manager.syncNow().getOrThrow()
            assertEquals(listOf("Sent version", "Edited while sending"), sentNames)
            assertEquals(listOf(sentRevision - 1, 0L, serverCursor), pulledSince, "only the no-op acknowledgement needs a full reconciliation pull")
        }
    }

    @Test
    fun `failed reconciliation stays pending in the saved cursor after the database and manager reopen`() {
        lateinit var local: SwonalDatabase
        val sentRevision = System.currentTimeMillis() + 60_000
        val serverCursor = sentRevision + 200
        var serverRoutine: StoredTemplateSyncRecord? = null
        var firstPush = true
        var failReconciliation = true
        val pulledSince = mutableListOf<Long>()
        val sentNames = mutableListOf<String>()
        withPeer({ request ->
            if (request.url.encodedPath.endsWith("/push")) {
                val sent = request.pushed()
                sentNames += sent.templates.map { it.name }
                if (firstPush) {
                    firstPush = false
                    serverRoutine = sent.templates.single().copy(name = "Newer server routine", updatedAtMs = sentRevision + 100)
                    runBlocking { local.updateTemplate("routine", name = "Edited while sending") }
                    """{"ok":true,"acceptedCounts":{"templates":1},"rejectedTemplates":[]}"""
                } else """{"ok":true,"acceptedCounts":{"templates":0},"rejectedTemplates":[]}"""
            } else {
                val since = request.url.queryParameter("since")?.toLongOrNull() ?: 0L
                pulledSince += since
                if (since == 0L && failReconciliation) {
                    failReconciliation = false
                    throw IOException("Simulated failed reconciliation pull")
                }
                SwonalJson.encodeToString(SyncPullResponse(
                    serverTimeMs = serverCursor,
                    templates = listOfNotNull(serverRoutine).filter { it.updatedAtMs > since }
                ))
            }
        }, fileBacked = true) { fixture ->
            val (db, manager) = fixture
            local = db
            val user = db.createUser("Lifter")
            db.createTemplate(user.id, "Sent version", null, emptyList(), idOverride = "routine")
            db.withTx { c ->
                c.prepare("UPDATE workout_templates SET updated_at_ms = ? WHERE id = 'routine'").useStmt { s ->
                    s.bindLong(1, sentRevision)
                    s.step()
                }
            }
            db.setSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS, (sentRevision - 1).toString())
            manager.syncNow().getOrThrow()
            assertEquals("Edited while sending", db.getTemplateById("routine")?.name)
            assertTrue(manager.syncNow().isFailure)
            assertEquals(0, db.countDirtySyncRows(), "the no-op push was acknowledged before the pull failed")
            assertEquals("0", db.getSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS), "replay intent must be durable before clearing the accepted revision")

            manager.stop()
            db.close()
            val reopened = SwonalDatabase(fixture.dbPath, PlaintextTestCipher)
            val restarted = fixture.managerFor(reopened)
            try {
                restarted.syncNow().getOrThrow()
                assertEquals("Newer server routine", reopened.getTemplateById("routine")?.name)
                assertEquals(0, reopened.countDirtySyncRows())
                assertEquals(serverCursor.toString(), reopened.getSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS))
                assertEquals(listOf(sentRevision - 1, 0L, 0L), pulledSince)
                assertEquals(listOf("Sent version", "Edited while sending"), sentNames)
            } finally {
                restarted.stop()
                reopened.close()
            }
        }
    }

    @Test
    fun `archive and delete revisions cannot be acknowledged by an earlier routine push after clock rollback`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        try {
            val user = db.createUser("Lifter")
            db.createTemplate(user.id, "Routine", null, emptyList(), idOverride = "routine")
            db.withTx { c ->
                c.prepare("UPDATE workout_templates SET updated_at_ms = ? WHERE id = 'routine'").useStmt { s ->
                    s.bindLong(1, System.currentTimeMillis() + 60_000)
                    s.step()
                }
            }
            val beforeArchive = db.collectSyncPushRequest()
            db.setTemplateArchived("routine", true)
            db.markPushedClean(beforeArchive)
            val beforeDelete = db.collectSyncPushRequest()
            assertEquals(1, beforeDelete.templates.size)
            assertTrue(beforeDelete.templates.single().updatedAtMs > beforeArchive.templates.single().updatedAtMs)
            db.deleteTemplate("routine")
            db.markPushedClean(beforeDelete)
            val afterDelete = db.collectSyncPushRequest().templates.single()
            assertTrue(afterDelete.updatedAtMs > beforeDelete.templates.single().updatedAtMs)
            assertNotNull(afterDelete.deletedAtMs)
        } finally {
            db.close()
        }
    }

    private class MemoryPrefs : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(k: String?, d: String?): String? = map[k] as? String ?: d
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
        override fun getInt(k: String?, d: Int): Int = map[k] as? Int ?: d
        override fun getLong(k: String?, d: Long): Long = map[k] as? Long ?: d
        override fun getFloat(k: String?, d: Float): Float = map[k] as? Float ?: d
        override fun getBoolean(k: String?, d: Boolean): Boolean = map[k] as? Boolean ?: d
        override fun contains(k: String?): Boolean = map.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) pending[k] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }
}
