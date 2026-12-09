package com.swonal.kiosk.server

import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.engine.LocalWorkoutEngine
import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.RestoreBundleDto
import com.swonal.kiosk.db.upsertFriendActivity
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.net.LocalDaemonFailSafeClient
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class EmbeddedSwonalServerTest {

    init {
        // The server notes Companion activity for the screen sleep timeout; SystemClock is stubbed on the JVM.
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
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

    private fun testContext(dir: File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    @Test
    fun `REST CRUD, PATCH, CSV export, restore bundle, path traversal guard, auth lock, and WebSocket work cleanly`() {
        val tempDir = Files.createTempDirectory("swonal-embedded-test-").toFile()
        val mediaDir = File(tempDir, "media").apply { mkdirs() }
        val prefs = SwonalPreferences(testContext(tempDir))
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val disableCalls = AtomicInteger(0)
        val mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/api/motor/disable") {
                    disableCalls.incrementAndGet()
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true,"status":"ok","mock_mode":true}""")
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"

        val seedJson = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()

        val repo = SwonalRepository(
            prefs = prefs,
            scope = testScope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
                scope = testScope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )

        runBlocking {
            repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = true)
            repo.refreshAppState()
        }

        val server = EmbeddedSwonalServer(
            repo = repo,
            port = 0,
            mediaDir = mediaDir,
            webAssetOpener = { rel ->
                if (rel == "index.html") ByteArrayInputStream("<html><body>Swonal SPA</body></html>".toByteArray()) else null
            },
            mediaAssetOpener = { name ->
                if (name == "bench.svg") ByteArrayInputStream("""<svg xmlns="http://www.w3.org/2000/svg"></svg>""".toByteArray()) else null
            },
            allowTestRemoteIpHeader = true
        )
        server.startServer()

        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        val baseUrl = "http://127.0.0.1:${server.listeningPort}"
        val jsonType = "application/json; charset=utf-8".toMediaType()

        try {
            // 0. Health endpoint includes syncProtocolVersion
            http.newCall(Request.Builder().url("$baseUrl/api/health").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val body = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("ok", body["status"]?.jsonPrimitive?.contentOrNull)
                assertEquals(
                    com.swonal.kiosk.sync.CloudSyncManager.SYNC_PROTOCOL_VERSION,
                    body["syncProtocolVersion"]?.jsonPrimitive?.int
                )
            }

            // 1. SPA HTML + bundled SVG asset
            http.newCall(Request.Builder().url("$baseUrl/companion").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                assertTrue(r.body?.string().orEmpty().contains("Swonal SPA"))
            }
            http.newCall(Request.Builder().url("$baseUrl/media/bench.svg").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                assertTrue(r.header("Content-Type").orEmpty().contains("image/svg+xml"))
            }

            // 2. Strict path traversal rejection
            http.newCall(Request.Builder().url("$baseUrl/media/..%2f..%2fetc%2fpasswd").get().build()).execute().use { r ->
                assertEquals(403, r.code)
            }
            http.newCall(Request.Builder().url("$baseUrl/media/../secret.txt").get().build()).execute().use { r ->
                assertTrue(r.code in listOf(400, 403, 404))
            }

            // 3. GET /api/state, POST /api/users, and PATCH /api/users/:id
            http.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val obj = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertTrue(obj["users"]?.jsonArray?.isNotEmpty() == true)
            }
            val createdUserId: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/users")
                    .post("""{"name":"Jordan","weightUnit":"KG"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                val u = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                createdUserId = u["id"]!!.jsonPrimitive.content
                assertEquals("Jordan", u["name"]!!.jsonPrimitive.content)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/users/$createdUserId")
                    .patch("""{"name":"Jordan Updated","accentColor":"#FF5500"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val u = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("Jordan Updated", u["name"]!!.jsonPrimitive.content)
                assertEquals("#FF5500", u["accentColor"]!!.jsonPrimitive.content)
            }
            // Week start: set by PATCH, kept when left out, 400 outside 1..7.
            fun patchUser(body: String) = http.newCall(
                Request.Builder().url("$baseUrl/api/users/$createdUserId").patch(body.toRequestBody(jsonType)).build()
            ).execute().use { r -> r.code to r.body?.string().orEmpty() }
            patchUser("""{"weekStart":2}""").let { (code, body) ->
                assertEquals(200, code)
                assertEquals(2, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }
            patchUser("""{"name":"Jordan Updated"}""").let { (code, body) ->
                assertEquals(200, code)
                assertEquals(2, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }
            for (bad in listOf("9", "0", "2.5", "7.5", "2147483648", "\"2\"", "true", "{}", "[2]")) {
                assertEquals(400, patchUser("""{"weekStart":$bad}""").first, bad)
            }
            // Integral numbers in any JSON spelling count, as on the server (zod).
            for ((spelled, day) in listOf("3.0" to 3, "4e0" to 4, "50e-1" to 5)) {
                patchUser("""{"weekStart":$spelled}""").let { (code, body) ->
                    assertEquals(200, code, spelled)
                    assertEquals(day, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
                }
            }
            assertEquals(200, patchUser("""{"weekStart":2}""").first)
            patchUser("""{"weekStart":null}""").let { (code, body) ->
                assertEquals(200, code)
                assertEquals(2, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }

            // POST /api/users takes a week start too, with the same checks.
            fun postUser(body: String) = http.newCall(
                Request.Builder().url("$baseUrl/api/users").post(body.toRequestBody(jsonType)).build()
            ).execute().use { r -> r.code to r.body?.string().orEmpty() }
            postUser("""{"name":"Sam","weekStart":7}""").let { (code, body) ->
                assertEquals(201, code)
                assertEquals(7, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"]!!.jsonPrimitive.content.toInt())
            }
            // Left out or null: none stored (each device shows its region's first day), as on the server.
            for (noDay in listOf("""{"name":"Kim","weekStart":null}""", """{"name":"Lee"}""")) {
                postUser(noDay).let { (code, body) ->
                    assertEquals(201, code, noDay)
                    assertEquals(JsonNull, SwonalJson.parseToJsonElement(body).jsonObject["weekStart"], noDay)
                }
            }
            for (bad in listOf("8", "2.5", "\"2\"")) {
                assertEquals(400, postUser("""{"name":"Bad","weekStart":$bad}""").first, bad)
            }
            assertTrue(runBlocking { repo.localEngine.listUsers() }.none { it.name == "Bad" })

            // 3b. Exercise ?q= filter and Transfer-Encoding: chunked PATCH body support
            http.newCall(Request.Builder().url("$baseUrl/api/exercises?q=bench").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val arr = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray
                assertTrue(arr.any { it.jsonObject["id"]?.jsonPrimitive?.content == "ex-bench" })
            }
            http.newCall(Request.Builder().url("$baseUrl/api/exercises?q=nonexistent").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val arr = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray
                assertEquals(0, arr.size)
            }
            val chunkedPatch = object : RequestBody() {
                override fun contentType(): MediaType = jsonType
                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8("""{"name":"Jordan Chunked"}""")
                }
            }
            http.newCall(Request.Builder().url("$baseUrl/api/users/$createdUserId").patch(chunkedPatch).build()).execute().use { r ->
                assertEquals(200, r.code)
                val u = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("Jordan Chunked", u["name"]!!.jsonPrimitive.content)
            }

            // 3c. Shared routines match exercises by name; unknown ones (import or queue) get the
            //     server app's 400 body: error + unknownExerciseIds + missingExercises.
            val refusedEventId = "e".repeat(64)
            val matchedEventId = "f".repeat(64)
            runBlocking {
                repo.localDb.upsertFriendActivity(
                    "cd".repeat(32), "Remote Friend", refusedEventId, 30102, IsoTime.nowIso(),
                    """{"type":"routine_share","name":"Remote","blocks":[{"items":[{"exerciseId":"remote-bench"},{"exerciseId":"remote-gone"}]}],""" +
                        """"exercises":[{"id":"remote-bench","name":" bench press "},{"id":"remote-gone","name":"Zercher Moonwalk"}]}"""
                )
                repo.localDb.upsertFriendActivity(
                    "cd".repeat(32), "Remote Friend", matchedEventId, 30102, IsoTime.nowIso(),
                    """{"type":"routine_share","name":"Remote","blocks":[{"items":[{"exerciseId":"remote-bench"}]}],"exercises":[{"id":"remote-bench","name":"BENCH PRESS"}]}"""
                )
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/friends/import-routine/u-alex/$refusedEventId").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(400, r.code)
                val body = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals(listOf("remote-gone"), body["unknownExerciseIds"]!!.jsonArray.map { it.jsonPrimitive.content })
                val missing = body["missingExercises"]!!.jsonArray.single().jsonObject
                assertEquals("Zercher Moonwalk", missing["name"]!!.jsonPrimitive.content)
                assertTrue(body["error"]!!.jsonPrimitive.content.contains("Zercher Moonwalk (remote-gone)"))
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/friends/import-routine/u-alex/$matchedEventId").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                val tpl = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                val item = tpl["blocks"]!!.jsonArray[0].jsonObject["items"]!!.jsonArray[0].jsonObject
                assertEquals("ex-bench", item["exerciseId"]!!.jsonPrimitive.content)
            }
            val staleTplId = runBlocking {
                // Lenient write (like sync/restore) so the routine can point at an exercise that doesn't exist.
                repo.localDb.createTemplate(
                    "u-alex", "Stale", null,
                    listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(exerciseId = "ex-gone"))))
                ).id
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/$staleTplId/queue").post("{}".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(400, r.code)
                val body = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals(listOf("ex-gone"), body["unknownExerciseIds"]!!.jsonArray.map { it.jsonPrimitive.content })
                assertTrue(body["error"]!!.jsonPrimitive.content.startsWith("Can't queue this routine"))
            }
            assertEquals(null, repo.localEngine.getSessionState().queuedWorkout)

            // 3d. Exercise notes: saved trimmed on create and PATCH; null or "" clears them; leaving them out keeps them.
            fun exerciseCall(method: String, path: String, body: String): Pair<Int, String?> =
                http.newCall(
                    Request.Builder().url("$baseUrl$path").method(method, body.toRequestBody(jsonType)).build()
                ).execute().use { r ->
                    val obj = if (r.code in 200..299) SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject else null
                    r.code to (if (method == "POST") obj?.get("id") else obj?.get("notes"))?.jsonPrimitive?.contentOrNull
                }
            fun storedNotes(id: String): String? =
                http.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { r ->
                    SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["exercises"]!!.jsonArray
                        .single { it.jsonObject["id"]?.jsonPrimitive?.content == id }
                        .jsonObject["notes"]?.jsonPrimitive?.contentOrNull
                }
            val (createCode, notesExId) = exerciseCall("POST", "/api/exercises", """{"name":"Notes Curl","muscleGroup":"Arms","notes":"  Keep elbows pinned.  "}""")
            assertEquals(201, createCode)
            val notesId = notesExId!!
            assertEquals("Keep elbows pinned.", storedNotes(notesId))
            assertEquals(200 to "Slow eccentric.", exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"Slow eccentric."}"""))
            assertEquals(200 to "Slow eccentric.", exerciseCall("PATCH", "/api/exercises/$notesId", """{"muscleGroup":"Back"}"""))
            assertEquals("Slow eccentric.", storedNotes(notesId))
            assertEquals(200 to null, exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":null}"""))
            assertEquals(null, storedNotes(notesId))
            exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"Back again."}""")
            assertEquals(200 to null, exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"   "}"""))
            assertEquals(null, storedNotes(notesId))
            val (blankCode, blankId) = exerciseCall("POST", "/api/exercises", """{"name":"Blank Notes Row","muscleGroup":"Back","notes":""}""")
            assertEquals(201, blankCode)
            assertEquals(null, storedNotes(blankId!!))
            val tooLong = "x".repeat(501)
            assertEquals(400, exerciseCall("POST", "/api/exercises", """{"name":"Too Long","muscleGroup":"Arms","notes":"$tooLong"}""").first)
            exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"Short."}""")
            assertEquals(400, exerciseCall("PATCH", "/api/exercises/$notesId", """{"notes":"$tooLong"}""").first)
            assertEquals("Short.", storedNotes(notesId))

            // 3e. muscleGroups must be strings, and place/sides/tracking strings from their lists: anything
            //     else is a 400 that changes nothing (as server-app's REST); null or left out keeps the value.
            fun storedField(id: String, field: String): String =
                http.newCall(Request.Builder().url("$baseUrl/api/exercises").get().build()).execute().use { r ->
                    SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray
                        .single { it.jsonObject["id"]?.jsonPrimitive?.content == id }
                        .jsonObject[field].toString()
                }
            assertEquals(200, exerciseCall("PATCH", "/api/exercises/$notesId", """{"muscleGroups":["Arms","Back"],"place":"off-tonal","sides":"alternating","tracking":"time"}""").first)
            for (bad in listOf(
                """{"muscleGroups":["Back",{}]}""",
                """{"muscleGroups":["Back",7]}""",
                """{"muscleGroups":["Back",null]}""",
                """{"place":{}}""",
                """{"sides":["together"]}""",
                """{"tracking":7}""",
                """{"place":true}"""
            )) {
                assertEquals(400, exerciseCall("PATCH", "/api/exercises/$notesId", bad).first, bad)
            }
            assertEquals(400, exerciseCall("POST", "/api/exercises", """{"name":"Bad Groups","muscleGroups":["Arms",{}]}""").first)
            assertEquals(200, exerciseCall("PATCH", "/api/exercises/$notesId", """{"place":null,"notes":"Short."}""").first)
            assertEquals("""["Arms","Back"]""", storedField(notesId, "muscleGroups"))
            assertEquals("\"off-tonal\"", storedField(notesId, "place"))
            assertEquals("\"alternating\"", storedField(notesId, "sides"))
            assertEquals("\"time\"", storedField(notesId, "tracking"))

            // 3f. Archive / unarchive and the list options (?archived=, ?sort=), as on the server app.
            val archTplId = runBlocking { repo.localDb.createTemplate("u-alex", "Archive Me", null, emptyList()).id }
            fun listIds(query: String): List<String> =
                http.newCall(Request.Builder().url("$baseUrl/api/templates?userId=u-alex$query").get().build()).execute().use { r ->
                    assertEquals(200, r.code)
                    SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
                }
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/$archTplId/archive").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val tpl = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertNotNull(tpl["archivedAt"]?.jsonPrimitive?.contentOrNull)
            }
            assertTrue(archTplId in listIds(""))
            assertFalse(archTplId in listIds("&archived=exclude"))
            assertEquals(listOf(archTplId), listIds("&archived=only"))
            assertEquals(listIds("&sort=name"), listIds("&sort=name&archived=include"))
            http.newCall(Request.Builder().url("$baseUrl/api/templates?sort=sideways").get().build()).execute().use { r ->
                assertEquals(400, r.code)
            }
            // /api/state (what the bundled web UI loads) flags it too.
            http.newCall(Request.Builder().url("$baseUrl/api/state").get().build()).execute().use { r ->
                val tpl = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["templates"]!!.jsonArray
                    .single { it.jsonObject["id"]?.jsonPrimitive?.content == archTplId }.jsonObject
                assertNotNull(tpl["archivedAt"]?.jsonPrimitive?.contentOrNull)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/$archTplId/unarchive").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals(null, SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["archivedAt"]?.jsonPrimitive?.contentOrNull)
            }
            assertTrue(archTplId in listIds("&archived=exclude"))
            http.newCall(
                Request.Builder().url("$baseUrl/api/templates/no-such-routine/archive").post("".toRequestBody(jsonType)).build()
            ).execute().use { r ->
                assertEquals(404, r.code)
            }

            // 4. Create session, log set, export CSV
            val sessId: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/sessions")
                    .post("""{"userId":"u-alex"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                sessId = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["id"]!!.jsonPrimitive.content
            }
            // No rest sent (a Companion Free Lift set): the lifter's Default Rest starts.
            runBlocking { repo.localEngine.setDefaultRestSec("u-alex", 25) }
            val beforeFreeSet = System.currentTimeMillis()
            http.newCall(
                Request.Builder().url("$baseUrl/api/sessions/$sessId/sets")
                    .post("""{"exerciseId":"ex-bench","setNumber":1,"weightLb":135,"repsCompleted":8}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                // No plan fields (a free lift, or an older client): stored as null.
                val setLog = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["setLog"]!!.jsonObject
                assertEquals(JsonNull, setLog["targetReps"])
            }
            val afterFreeSet = System.currentTimeMillis()
            val freeRestEndsAt = repo.localEngine.getSessionState().restTimerEndsAt
            assertNotNull(freeRestEndsAt, "the Default Rest started")
            // Started while the request ran: 25 s from some moment between the two clock reads.
            assertTrue(
                freeRestEndsAt!! in (beforeFreeSet + 25_000L)..(afterFreeSet + 25_000L),
                "a 25 s rest (ends ${freeRestEndsAt - beforeFreeSet} ms after the request started)"
            )
            runBlocking { repo.localEngine.setDefaultRestSec("u-alex", 60) }
            // A routine set carries its plan (web kiosk / companion through the embedded server).
            http.newCall(
                Request.Builder().url("$baseUrl/api/sessions/$sessId/sets")
                    .post(
                        """{"exerciseId":"ex-bench","setNumber":2,"weightLb":135,"repsCompleted":7,"targetReps":10,"targetWeightLb":135,"blockIndex":0,"stepIndex":1}"""
                            .toRequestBody(jsonType)
                    )
                    .build()
            ).execute().use { r ->
                assertEquals(201, r.code)
                val setLog = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["setLog"]!!.jsonObject
                assertEquals(10, setLog["targetReps"]!!.jsonPrimitive.int)
                assertEquals(1, setLog["stepIndex"]!!.jsonPrimitive.int)
            }
            http.newCall(Request.Builder().url("$baseUrl/api/export/sessions.csv?userId=u-alex").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                val csv = r.body?.string().orEmpty()
                assertTrue(csv.contains("SessionId,Routine,StartedAt"))
                assertTrue(csv.contains("Bench Press"))
                assertTrue(csv.contains("135"))
            }

            // 5. GET + POST /api/admin/restore/json roundtrip
            val bundleRaw: String
            http.newCall(Request.Builder().url("$baseUrl/api/admin/restore/json").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                bundleRaw = r.body?.string().orEmpty()
                val bundle = SwonalJson.decodeFromString(RestoreBundleDto.serializer(), bundleRaw)
                assertTrue(bundle.sessions.any { it.id == sessId })
                val planned = bundle.setLogs.single { it.sessionId == sessId && it.setNumber == 2 }
                assertEquals(listOf(10, 0, 1), listOf(planned.targetReps, planned.blockIndex, planned.stepIndex))
                assertEquals(135.0, planned.targetWeightLb)
                assertEquals(null, bundle.setLogs.single { it.sessionId == sessId && it.setNumber == 1 }.targetReps)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/admin/restore/json")
                    .post(bundleRaw.toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertTrue(r.body?.string().orEmpty().contains(""""ok":true"""))
            }

            // 6. Real OkHttp WebSocket on /ws + ping/pong + safe close while Kiosk UI alive
            repo.markUiHeartbeat(true)
            val wsMessages = CopyOnWriteArrayList<String>()
            val initLatch = CountDownLatch(2)
            val pongLatch = CountDownLatch(1)
            val closedLatch = CountDownLatch(1)
            val ws = http.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:${server.listeningPort}/ws").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"ping"}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        wsMessages += text
                        initLatch.countDown()
                        if (text.contains(""""type":"pong"""")) {
                            pongLatch.countDown()
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closedLatch.countDown()
                    }
                }
            )
            assertTrue(initLatch.await(5, TimeUnit.SECONDS))
            assertTrue(pongLatch.await(5, TimeUnit.SECONDS))
            assertTrue(wsMessages.any { it.contains(""""type":"session_state"""") })
            assertTrue(wsMessages.any { it.contains(""""type":"telemetry"""") })

            // 6b. Companion set_weight profile reaches the daemon path in lower case (the daemon refuses
            // "ECCENTRIC"), smart_flex is accepted, and an unknown profile gets an error frame.
            // repo.setWeight records the profile it sends in the optimistic telemetry.
            fun awaitProfileMode(expected: String): String {
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline && repo.telemetryFlow.value.profileMode != expected) {
                    Thread.sleep(20)
                }
                return repo.telemetryFlow.value.profileMode
            }
            ws.send("""{"type":"set_weight","weight_lb":20,"profile":"eccentric","modifier_pct":25}""")
            assertEquals("eccentric", awaitProfileMode("eccentric"))
            ws.send("""{"type":"set_weight","weight_lb":20,"profile":"SMART_FLEX","modifier_pct":25}""")
            assertEquals("smart_flex", awaitProfileMode("smart_flex"))
            ws.send("""{"type":"set_weight","weight_lb":20,"profile":"bogus"}""")
            val errDeadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < errDeadline && wsMessages.none { it.contains("Invalid weight profile") }) {
                Thread.sleep(20)
            }
            assertTrue(wsMessages.any { it.contains("Invalid weight profile") })
            assertEquals("smart_flex", repo.telemetryFlow.value.profileMode)

            ws.close(1000, "phone locked")
            closedLatch.await(3, TimeUnit.SECONDS)
            Thread.sleep(150)
            // Kiosk UI heartbeat is alive -> phone WS disconnect must NEVER disable Kiosk weight!
            assertEquals(0, disableCalls.get())

            // 7. Passcode lock blocks non-loopback requests until /api/auth/login succeeds
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/configure")
                    .post("""{"enabled":true,"passcode":"2468","trustLocalhost":true}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/users")
                    .header("x-swonal-test-remote-ip", "192.168.1.42")
                    .get()
                    .build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
            val sessionCookie: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/login")
                    .header("x-swonal-test-remote-ip", "192.168.1.42")
                    .post("""{"passcode":"2468"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val setCookie = r.header("Set-Cookie")
                assertNotNull(setCookie)
                sessionCookie = setCookie!!.substringBefore(';')
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/users")
                    .header("x-swonal-test-remote-ip", "192.168.1.42")
                    .header("Cookie", sessionCookie)
                    .get()
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertFalse(r.body?.string().isNullOrBlank())
            }

            // 8. CSWSH WebSocket Origin check rejects evil external origins with 403
            val cswshLatch = CountDownLatch(1)
            val cswshCode = AtomicInteger(0)
            http.newWebSocket(
                Request.Builder()
                    .url("ws://127.0.0.1:${server.listeningPort}/ws")
                    .header("Origin", "https://evil.example")
                    .build(),
                object : WebSocketListener() {
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        cswshCode.set(response?.code ?: -1)
                        cswshLatch.countDown()
                    }
                }
            )
            assertTrue(cswshLatch.await(3, TimeUnit.SECONDS))
            assertEquals(403, cswshCode.get())

            // 9. Loopback logged-in client sees authenticated=true even when trustLocalhost=false
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/configure")
                    .post("""{"enabled":true,"passcode":"2468","trustLocalhost":false}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }
            val localCookie: String
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/login")
                    .post("""{"passcode":"2468"}""".toRequestBody(jsonType))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                localCookie = r.header("Set-Cookie")!!.substringBefore(';')
            }
            http.newCall(
                Request.Builder().url("$baseUrl/api/auth/status")
                    .header("Cookie", localCookie)
                    .get()
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val st = SwonalJson.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                assertEquals("true", st["authenticated"]?.jsonPrimitive?.content)
            }
        } finally {
            server.stopServer()
            mockDaemon.stop()
            testScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
