package com.swonal.kiosk.sync

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SyncMode
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class CloudRestoreCursorTest {
    @Test
    fun `restore uses the server snapshot cursor and retains an intervening write across two pulls`() {
        assertRestoreAndPulls("\"serverTimeMs\":10000,", 10_000L)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "\"serverTimeMs\":null,", "\"serverTimeMs\":-1,"])
    fun `legacy or invalid restore watermark replays from zero`(watermark: String) {
        assertRestoreAndPulls(watermark, 0L)
    }

    private fun assertRestoreAndPulls(watermark: String, expectedCursor: Long) {
        // The kiosk's real wall clock is ahead of this synthetic server clock. A client-time
        // cursor misses the write at 11000 on the first pull, then advances past it forever.
        assertTrue(System.currentTimeMillis() > 13_000L)
        val dir = Files.createTempDirectory("swonal-restore-cursor-").toFile()
        val memoryPrefs = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = memoryPrefs
            override fun getApplicationContext(): Context = this
        }
        val prefs = SwonalPreferences(context)
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cursors = Collections.synchronizedList(mutableListOf<Long>())
        val pulls = AtomicInteger(0)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.method == Method.POST) session.parseBody(HashMap())
                val json = when (session.uri) {
                    "/api/sync/restore-bundle" -> """{"version":1,$watermark"exportedAt":"1970-01-01T00:00:10Z"}"""
                    "/api/sync/push" -> """{"ok":true,"acceptedCounts":{}}"""
                    "/api/sync/pull" -> {
                        val since = session.parameters["since"]!!.single().toLong()
                        cursors.add(since)
                        val users = if (since < 11_000L) """[{
                            "id":"after-restore","name":"Remote profile","avatarColor":"#3B82F6",
                            "preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#00F0FF",
                            "weightUnit":"LB","createdAt":"1970-01-01T00:00:11Z",
                            "updatedAt":"1970-01-01T00:00:11Z","updatedAtMs":11000
                        }]""" else "[]"
                        """{"serverTimeMs":${12_000L + pulls.getAndIncrement() * 1000L},"users":$users}"""
                    }
                    else -> return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}")
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", json)
            }
        }
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        prefs.syncMode = SyncMode.SERVER_SYNC
        prefs.syncServerUrl = "http://127.0.0.1:${server.listeningPort}"
        val manager = CloudSyncManager(db, LocalWorkoutEngine(db), prefs, scope)
        try {
            runBlocking {
                val restored = manager.restoreFromServer()
                assertTrue(restored.isSuccess, restored.exceptionOrNull()?.toString())
                assertEquals(expectedCursor.toString(), db.getSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS))
                assertEquals("true", db.getSetting(LocalWorkoutEngine.SETTING_INITIAL_SERVER_IMPORT_DONE))

                val first = manager.syncNow()
                assertTrue(first.isSuccess, first.exceptionOrNull()?.toString())
                assertEquals("Remote profile", db.getUserById("after-restore")?.name)
                assertEquals("12000", db.getSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS))

                val second = manager.syncNow()
                assertTrue(second.isSuccess, second.exceptionOrNull()?.toString())
                assertEquals(listOf(expectedCursor, 12_000L), cursors.toList())
                assertEquals(listOf("after-restore"), db.listUsers().map { it.id })
                assertEquals("13000", db.getSetting(LocalWorkoutEngine.SETTING_SYNC_CURSOR_MS))
            }
        } finally {
            manager.stop()
            scope.cancel()
            server.stop()
            db.close()
            dir.deleteRecursively()
        }
    }

    private class MemoryPrefs : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, default: String?): String? = values[key] as? String ?: default
        override fun getStringSet(key: String?, default: MutableSet<String>?): MutableSet<String>? = default
        override fun getInt(key: String?, default: Int): Int = values[key] as? Int ?: default
        override fun getLong(key: String?, default: Long): Long = values[key] as? Long ?: default
        override fun getFloat(key: String?, default: Float): Float = values[key] as? Float ?: default
        override fun getBoolean(key: String?, default: Boolean): Boolean = values[key] as? Boolean ?: default
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, value: MutableSet<String>?) = apply { if (key != null) pending[key] = value }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) values.clear()
                pending.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
            }
        }
    }
}
