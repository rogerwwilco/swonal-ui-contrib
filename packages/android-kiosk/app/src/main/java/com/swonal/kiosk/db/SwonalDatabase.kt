package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.history.HistoryEditSync
import com.swonal.kiosk.db.history.keepWorkoutLiveUnlocked
import com.swonal.kiosk.db.history.LIVE_SESSION_VOLUME_SQL
import com.swonal.kiosk.db.history.PrLog
import com.swonal.kiosk.db.history.derivedPrsUnlocked
import com.swonal.kiosk.db.history.PrRule
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.ExerciseName
import com.swonal.kiosk.model.MissingExercise
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.PersonalRecord
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.ArchivedFilter
import com.swonal.kiosk.model.RoutineCopy
import com.swonal.kiosk.model.RoutineListOrder
import com.swonal.kiosk.model.RoutineSort
import com.swonal.kiosk.model.SessionTemplateSummary
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SetLogExerciseSummary
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SharedExerciseRef
import com.swonal.kiosk.model.SharedRoutineExercises
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.heartrate.HeartRateSummary
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.io.File
import java.util.UUID

/**
 * Thread-safe bundled SQLite (3.46+) persistence layer for Standalone-First Swonal Kiosk.
 * Works identically on Android 6.0 (API 23, arm64-v8a) and host JVM JUnit 5 tests.
 */
class SwonalDatabase(
    private val dbPath: String,
    internal val cipher: SecretCipher = PlaintextTestCipher
) : Closeable {
    private val driver = BundledSQLiteDriver()
    internal val dbMutex = Mutex()

    /**
     * Whether this instance's first open has already resolved prepared sessions left from an
     * earlier run (see [sweepPreparedSessionsUnlocked]). Read and written only under [dbMutex].
     */
    private var preparedSweepDone = false

    /** Test hook: runs in workoutDetail after the lifter's sets are read, before the PR log and comparisons. */
    @Volatile
    internal var afterWorkoutDetailSetsForTest: (() -> Unit)? = null

    /** Test hook: runs inside [discardPreparedSession]'s transaction, before its DELETE. */
    @Volatile
    internal var beforePreparedDiscardForTest: (() -> Unit)? = null

    /** Test hook: runs in historyLifetime and historyYearInReview after the workouts are read, before the rest. */
    @Volatile
    internal var afterLifetimeWorkoutsForTest: (() -> Unit)? = null

    /** Test hook: runs inside [markSessionDirty]'s transaction, before its UPDATE. */
    @Volatile
    internal var beforeMarkSessionDirtyForTest: (() -> Unit)? = null

    /** Test hook: runs in historyPeriodStats after the totals are read, before the PR count and muscle groups. */
    @Volatile
    internal var afterSummaryTotalsForTest: (() -> Unit)? = null

    /** Test hook: runs in [close] on the closing thread, right before it waits for [dbMutex]. */
    @Volatile
    internal var beforeCloseLockForTest: (() -> Unit)? = null

    /** Test hook: runs with each connection [ensureOpenUnlocked] opens, before it's set up. */
    @Volatile
    internal var afterDriverOpenForTest: ((SQLiteConnection) -> Unit)? = null

    /**
     * Test hook: runs in each award read (db/achievements) after its reads, on the reading thread still
     * holding [dbMutex] (so it must not take the lock itself).
     */
    @Volatile
    internal var afterAwardReadsForTest: (() -> Unit)? = null

    /**
     * Test hook: runs in `awardsFor` (db/achievements) only, on the reading thread holding [dbMutex],
     * after the PR replay and the exercise read and before the lifter's own reads (so it must not take
     * the lock itself).
     */
    @Volatile
    internal var beforeAwardLifterReadForTest: (() -> Unit)? = null

    @Volatile
    private var conn: SQLiteConnection? = null

    /**
     * Set once by [close], under [dbMutex]. After it, [withDb] and [withTx] throw
     * [DatabaseClosedException] instead of reopening: a closed instance never touches a
     * connection again.
     */
    @Volatile
    private var closed = false

    // The lock is taken and released on Dispatchers.IO, so releasing it never waits for the
    // caller's own thread: a [close] blocking that thread (the main thread, say) can't deadlock.
    internal suspend fun <T> withDb(block: (SQLiteConnection) -> T): T = withContext(Dispatchers.IO) {
        dbMutex.withLock {
            val c = ensureOpenUnlocked()
            block(c)
        }
    }

    /**
     * Runs [block] in a transaction. [afterCommit] gets its result once it commits, still under the
     * database lock, so no later transaction runs before it; it must not suspend or block.
     */
    internal suspend fun <T> withTx(afterCommit: (T) -> Unit = {}, block: (SQLiteConnection) -> T): T = withContext(Dispatchers.IO) {
        dbMutex.withLock {
            val c = ensureOpenUnlocked()
            inTxUnlocked(c) { block(c) }.also(afterCommit)
        }
    }

    private fun ensureOpenUnlocked(): SQLiteConnection {
        if (closed) throw DatabaseClosedException()
        conn?.let { return it }
        if (dbPath != ":memory:") {
            File(dbPath).parentFile?.mkdirs()
        }
        val opened = driver.open(dbPath)
        // Set up before it's published: if a step throws (a migration, the PR log's replay), the
        // connection is closed here, as [close] only sees a published one, and the next call
        // opens a fresh one.
        try {
            afterDriverOpenForTest?.invoke(opened)
            runCatching { opened.execSQL("PRAGMA journal_mode = WAL;") }
            opened.execSQL("PRAGMA synchronous = NORMAL;")
            opened.execSQL("PRAGMA foreign_keys = ON;")
            opened.execSQL("PRAGMA busy_timeout = 5000;")
            migrateSchemaUnlocked(opened)
            if (!preparedSweepDone) {
                preparedSweepDone = true
                runCatching { sweepPreparedSessionsUnlocked(opened) }
            }
        } catch (t: Throwable) {
            runCatching { opened.close() }
            throw t
        }
        conn = opened
        return opened
    }

    private fun migrateSchemaUnlocked(c: SQLiteConnection) {
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS users (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                avatar_color TEXT NOT NULL DEFAULT '#3B82F6',
                preferred_music_provider TEXT NOT NULL DEFAULT 'spotify',
                theme_mode TEXT NOT NULL DEFAULT 'dark',
                accent_color TEXT NOT NULL DEFAULT '#00F0FF',
                weight_unit TEXT NOT NULL DEFAULT 'LB',
                nostr_priv_key_enc TEXT,
                nostr_pub_key_hex TEXT,
                nostr_npub TEXT,
                nostr_relays_json TEXT,
                share_workouts INTEGER NOT NULL DEFAULT 1,
                demo_pip_enabled INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                deleted_at_ms INTEGER,
                dirty_sync INTEGER NOT NULL DEFAULT 0,
                week_start INTEGER
            );
            """.trimIndent()
        )
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS exercises (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL UNIQUE,
                muscle_group TEXT NOT NULL,
                accessory TEXT NOT NULL DEFAULT 'HANDLES',
                recommended_height INTEGER NOT NULL DEFAULT 4,
                recommended_rotation INTEGER NOT NULL DEFAULT 2,
                recommended_angle INTEGER NOT NULL DEFAULT 1,
                unilateral INTEGER NOT NULL DEFAULT 0,
                notes TEXT,
                media_url TEXT,
                updated_at_ms INTEGER NOT NULL,
                deleted_at_ms INTEGER,
                dirty_sync INTEGER NOT NULL DEFAULT 0,
                allowed_heights TEXT NOT NULL DEFAULT '',
                allowed_rotations TEXT NOT NULL DEFAULT '',
                allowed_angles TEXT NOT NULL DEFAULT '',
                catalog_key TEXT,
                catalog_rev INTEGER,
                catalog_hash TEXT,
                muscle_groups TEXT,
                place TEXT,
                sides TEXT,
                tracking TEXT
            );
            """.trimIndent()
        )
        // Existing installs: add arm-position set columns (comma lists, '' = recommended value only).
        ensureColumnUnlocked(c, "exercises", "allowed_heights", "TEXT NOT NULL DEFAULT ''")
        ensureColumnUnlocked(c, "exercises", "allowed_rotations", "TEXT NOT NULL DEFAULT ''")
        ensureColumnUnlocked(c, "exercises", "allowed_angles", "TEXT NOT NULL DEFAULT ''")
        // Existing installs: built-in catalog bookkeeping (NULL key = the user's own exercise).
        ensureColumnUnlocked(c, "exercises", "catalog_key", "TEXT")
        ensureColumnUnlocked(c, "exercises", "catalog_rev", "INTEGER")
        ensureColumnUnlocked(c, "exercises", "catalog_hash", "TEXT")
        // Existing installs: catalog part 3 fields. NULL = no value yet; reads use the default
        // (muscle_groups = [muscle_group], place tonal, sides from unilateral, tracking reps).
        ensureColumnUnlocked(c, "exercises", "muscle_groups", "TEXT")
        ensureColumnUnlocked(c, "exercises", "place", "TEXT")
        ensureColumnUnlocked(c, "exercises", "sides", "TEXT")
        ensureColumnUnlocked(c, "exercises", "tracking", "TEXT")
        // Existing installs: per-profile week start (Calendar day constant, NULL = region default).
        ensureColumnUnlocked(c, "users", "week_start", "INTEGER")
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS workout_templates (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                name TEXT NOT NULL,
                description TEXT,
                blocks_json TEXT NOT NULL,
                schedule_days_json TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                deleted_at_ms INTEGER,
                dirty_sync INTEGER NOT NULL DEFAULT 0,
                archived_at_ms INTEGER
            );
            """.trimIndent()
        )
        // Existing installs: archived routines (NULL = not archived; hidden from the main list, not deleted).
        ensureColumnUnlocked(c, "workout_templates", "archived_at_ms", "INTEGER")
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS workout_sessions (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                template_id TEXT REFERENCES workout_templates(id) ON DELETE SET NULL,
                started_at TEXT NOT NULL,
                completed_at TEXT,
                total_volume REAL NOT NULL DEFAULT 0.0,
                updated_at_ms INTEGER NOT NULL,
                dirty_sync INTEGER NOT NULL DEFAULT 0
            );
            """.trimIndent()
        )
        // Existing installs: 1 = a prepared start not yet admitted (see createSession).
        ensureColumnUnlocked(c, "workout_sessions", "prepared", "INTEGER NOT NULL DEFAULT 0")
        ensureColumnUnlocked(c, "workout_sessions", "heart_rate_summary_json", "TEXT")
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS set_logs (
                id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL REFERENCES workout_sessions(id) ON DELETE CASCADE,
                exercise_id TEXT NOT NULL REFERENCES exercises(id),
                set_number INTEGER NOT NULL,
                mode TEXT NOT NULL DEFAULT 'standard',
                modifier_pct INTEGER NOT NULL DEFAULT 0,
                weight_lb REAL NOT NULL,
                reps_completed INTEGER NOT NULL,
                volume_lb REAL NOT NULL,
                rpe REAL,
                timestamp TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                dirty_sync INTEGER NOT NULL DEFAULT 0,
                target_reps INTEGER,
                target_weight_lb REAL,
                block_index INTEGER,
                step_index INTEGER
            );
            """.trimIndent()
        )
        // Existing installs: the routine's plan for each set (SetPlan); older rows stay NULL = unknown.
        ensureColumnUnlocked(c, "set_logs", "target_reps", "INTEGER")
        ensureColumnUnlocked(c, "set_logs", "target_weight_lb", "REAL")
        ensureColumnUnlocked(c, "set_logs", "block_index", "INTEGER")
        ensureColumnUnlocked(c, "set_logs", "step_index", "INTEGER")
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS personal_records (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                exercise_id TEXT NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
                one_rep_max_est REAL NOT NULL,
                max_weight_lb REAL NOT NULL,
                updated_at TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                dirty_sync INTEGER NOT NULL DEFAULT 0,
                UNIQUE(user_id, exercise_id)
            );
            """.trimIndent()
        )
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS music_integrations (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                provider TEXT NOT NULL,
                access_token_enc TEXT,
                refresh_token_enc TEXT,
                token_expiry INTEGER,
                preferred_device_id TEXT,
                metadata_json TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                UNIQUE(user_id, provider)
            );
            """.trimIndent()
        )
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS friends (
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                npub TEXT NOT NULL,
                pubkey_hex TEXT NOT NULL,
                display_name TEXT NOT NULL,
                avatar_url TEXT,
                relays_json TEXT,
                last_seen_at TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                deleted_at_ms INTEGER,
                dirty_sync INTEGER NOT NULL DEFAULT 0,
                UNIQUE(user_id, pubkey_hex)
            );
            """.trimIndent()
        )
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS friend_activities (
                id TEXT PRIMARY KEY,
                friend_pubkey_hex TEXT NOT NULL,
                friend_display_name TEXT,
                event_id TEXT NOT NULL UNIQUE,
                kind INTEGER NOT NULL,
                created_at TEXT NOT NULL,
                content_json TEXT NOT NULL,
                received_at TEXT NOT NULL
            );
            """.trimIndent()
        )
        // Signed Nostr deletion requests (NIP-09, kind 5): ours and those our friends published. The
        // feed hides what they delete even when a relay keeps it. For ours, relay_status_json records
        // each relay's answer; relays that did not accept are sent the same signed request again.
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS nostr_deletions (
                id TEXT PRIMARY KEY,
                author_pubkey_hex TEXT NOT NULL,
                created_at_sec INTEGER NOT NULL,
                event_json TEXT NOT NULL,
                own INTEGER NOT NULL DEFAULT 0,
                relay_status_json TEXT NOT NULL DEFAULT '{}',
                attempts INTEGER NOT NULL DEFAULT 0,
                last_attempt_ms INTEGER NOT NULL DEFAULT 0,
                received_at_ms INTEGER NOT NULL
            );
            """.trimIndent()
        )
        // An early build of this table had a single relays_ok count instead of per-relay answers.
        ensureColumnUnlocked(c, "nostr_deletions", "relay_status_json", "TEXT NOT NULL DEFAULT '{}'")
        ensureColumnUnlocked(c, "nostr_deletions", "attempts", "INTEGER NOT NULL DEFAULT 0")
        ensureColumnUnlocked(c, "nostr_deletions", "last_attempt_ms", "INTEGER NOT NULL DEFAULT 0")
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_settings (
                key TEXT PRIMARY KEY,
                value_json TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL
            );
            """.trimIndent()
        )
        c.execSQL(
            """
            CREATE TABLE IF NOT EXISTS exercise_settings (
                user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                exercise_id TEXT NOT NULL REFERENCES exercises(id) ON DELETE CASCADE,
                scope TEXT NOT NULL DEFAULT 'free',
                weight_lb REAL NOT NULL,
                mode TEXT NOT NULL DEFAULT 'standard',
                modifier_pct INTEGER NOT NULL DEFAULT 0,
                accessory TEXT NOT NULL DEFAULT 'HANDLES',
                last_reps INTEGER,
                last_target_reps INTEGER,
                updated_at TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY(user_id, exercise_id, scope)
            );
            """.trimIndent()
        )
        // Pre-release builds of remembered settings used one row per (lifter, exercise) in exercise_prefs.
        // Carry those rows over (Free Lift rows, and routine rows under their rep goal), then drop it.
        if (tableExistsUnlocked(c, "exercise_prefs")) {
            c.execSQL(
                """
                INSERT OR IGNORE INTO exercise_settings(
                    user_id, exercise_id, scope, weight_lb, mode, modifier_pct, accessory,
                    last_reps, last_target_reps, updated_at, updated_at_ms
                )
                SELECT user_id, exercise_id,
                       CASE WHEN last_target_reps IS NULL THEN 'free' ELSE 'routine:' || last_target_reps END,
                       weight_lb, mode, modifier_pct, accessory, last_reps, last_target_reps, updated_at, updated_at_ms
                FROM exercise_prefs
                WHERE user_id IN (SELECT id FROM users) AND exercise_id IN (SELECT id FROM exercises);
                """.trimIndent()
            )
            // A routine row's attachment is the lifter's last one on the exercise too: the routine scope above
            // doesn't feed the remembered attachment, so it also goes into the attachment scope (the newest such
            // row per lifter and exercise; an attachment row already there wins).
            c.execSQL(
                """
                INSERT OR IGNORE INTO exercise_settings(
                    user_id, exercise_id, scope, weight_lb, mode, modifier_pct, accessory,
                    last_reps, last_target_reps, updated_at, updated_at_ms
                )
                SELECT p.user_id, p.exercise_id, 'attachment', p.weight_lb, 'standard', 0, p.accessory,
                       NULL, NULL, p.updated_at, p.updated_at_ms
                FROM exercise_prefs p
                WHERE p.last_target_reps IS NOT NULL AND TRIM(p.accessory) != ''
                  AND p.user_id IN (SELECT id FROM users) AND p.exercise_id IN (SELECT id FROM exercises)
                  AND p.updated_at_ms = (
                      SELECT MAX(q.updated_at_ms) FROM exercise_prefs q
                      WHERE q.user_id = p.user_id AND q.exercise_id = p.exercise_id
                        AND q.last_target_reps IS NOT NULL AND TRIM(q.accessory) != ''
                  );
                """.trimIndent()
            )
            c.execSQL("DROP TABLE exercise_prefs;")
        }
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_exercise_settings_recent ON exercise_settings(user_id, updated_at_ms DESC);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_templates_user ON workout_templates(user_id);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_user_started ON workout_sessions(user_id, started_at DESC);")
        // The routine list's "last completed" per routine (Recently done sort).
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_template ON workout_sessions(template_id, completed_at);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_setlogs_session ON set_logs(session_id, timestamp ASC);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_setlogs_exercise ON set_logs(exercise_id, timestamp DESC);")
        // Each set records its own lifter (partner mode logs several lifters into one session).
        // Existing rows get their session's owner, flagged as inferred (user_id_inferred = 1) so a
        // later pull that carries the real lifter can replace it; the back-fill doesn't mark rows dirty.
        ensureColumnUnlocked(c, "set_logs", "user_id", "TEXT")
        ensureColumnUnlocked(c, "set_logs", "user_id_inferred", "INTEGER NOT NULL DEFAULT 0")
        c.execSQL(
            "UPDATE set_logs SET user_id = (SELECT ws.user_id FROM workout_sessions ws WHERE ws.id = set_logs.session_id), user_id_inferred = 1 WHERE user_id IS NULL;"
        )
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_setlogs_user_time ON set_logs(user_id, timestamp);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_setlogs_user_ex_time ON set_logs(user_id, exercise_id, timestamp);")
        // History deletion marks (local only for now; sync carries them later). History queries skip marked rows.
        ensureColumnUnlocked(c, "set_logs", "deleted_at_ms", "INTEGER")
        ensureColumnUnlocked(c, "workout_sessions", "deleted_at_ms", "INTEGER")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_friends_user ON friends(user_id);")
        c.execSQL("CREATE INDEX IF NOT EXISTS idx_friend_act_created ON friend_activities(created_at DESC);")
        PrLog.createSchemaUnlocked(c)
        PrLog.upgradeIfNeededUnlocked(c)
    }

    /**
     * Resolves prepared sessions (`prepared = 1`) left by an earlier run that stopped between a
     * start's prepare and its admit or discard: one with no sets is deleted, one with sets is
     * admitted and marked for sync. Runs once per instance, on its first open under [dbMutex],
     * before this instance can have created a prepared row of its own, so it never touches a start
     * in flight. The active session is not restored at startup, so no swept row is active. If it
     * fails, the rows stay hidden and the next launch retries.
     */
    private fun sweepPreparedSessionsUnlocked(c: SQLiteConnection) {
        inTxUnlocked(c) {
            c.execSQL(
                """
                DELETE FROM workout_sessions
                WHERE prepared = 1
                  AND NOT EXISTS (SELECT 1 FROM set_logs sl WHERE sl.session_id = workout_sessions.id)
                """.trimIndent()
            )
            c.execSQL("UPDATE workout_sessions SET prepared = 0, dirty_sync = 1 WHERE prepared = 1")
        }
    }

    private fun tableExistsUnlocked(c: SQLiteConnection, table: String): Boolean =
        c.prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?").useStmt { s ->
            s.bindText(1, table)
            s.step()
        }

    private fun ensureColumnUnlocked(c: SQLiteConnection, table: String, column: String, decl: String) {
        val exists = c.prepare("PRAGMA table_info($table)").useStmt { s ->
            var found = false
            while (s.step()) {
                if (s.getText(1) == column) found = true
            }
            found
        }
        if (!exists) c.execSQL("ALTER TABLE $table ADD COLUMN $column $decl;")
    }

    internal inline fun <T> inTxUnlocked(c: SQLiteConnection, block: () -> T): T {
        c.execSQL("BEGIN IMMEDIATE;")
        try {
            val res = block()
            c.execSQL("COMMIT;")
            return res
        } catch (t: Throwable) {
            runCatching { c.execSQL("ROLLBACK;") }
            throw t
        }
    }

    /**
     * Runs at every start. Built-in exercises: [catalog] is reconciled with the table
     * ([reconcileExerciseCatalogUnlocked]: missing moves inserted, untouched ones updated, the
     * owner's edits kept); without one (unreadable asset), `exercises` in [seedJson] seed an empty
     * table. [catalogInsertsDirty] queues the catalog's writes for the server push (sync configured).
     * Then demo users, routines and PRs go into an install without a live profile.
     *
     * The demo routines and PRs refer to catalog ids. An older install (or one whose ids were
     * remapped onto a server's) keeps its own ids for the built-ins, so each reference is resolved
     * against the library: by id, then by the catalog entry's name. A PR whose exercise isn't there
     * is skipped, and so is a routine with such an exercise, instead of failing the whole seed.
     */
    suspend fun seedIfEmpty(
        seedJson: String,
        includeDemoUsersAndRoutines: Boolean = true,
        catalog: BuiltInExerciseCatalog? = null,
        catalogInsertsDirty: Boolean = false
    ): CatalogReconcileReport? {
        val seed = SwonalJson.decodeFromString<SeedCatalogDto>(seedJson)
        val exercises = catalog?.entries?.map { it.toExercise() } ?: seed.exercises
        return withTx { c ->
            // Seed placeholder records with epoch+1ms (NOT wall-clock now) so any real server-app
            // profile, routine, exercise, or PR always has a newer updated_at_ms and wins LWW sync.
            val seedMs = 1L
            val seedIso = IsoTime.formatUtc(seedMs)

            val report = catalog?.let { reconcileInSavepointUnlocked(c, it, catalogInsertsDirty) }
            if (catalog == null) {
                val exCount = queryLongUnlocked(c, "SELECT COUNT(*) FROM exercises WHERE deleted_at_ms IS NULL")
                if (exCount == 0L) {
                    for (ex in exercises) insertOrIgnoreExerciseUnlocked(c, ex, seedMs)
                }
            }

            if (includeDemoUsersAndRoutines) {
                val catalogById = exercises.associateBy { it.id }
                val resolved = HashMap<String, String?>()
                fun libraryExerciseId(seedId: String): String? = resolved.getOrPut(seedId) {
                    resolveSeedExerciseIdUnlocked(c, seedId, catalogById[seedId]?.name, catalogById[seedId]?.catalogKey)
                }
                val userCount = queryLongUnlocked(c, "SELECT COUNT(*) FROM users WHERE deleted_at_ms IS NULL")
                if (userCount == 0L) {
                    for (u in seed.users) {
                        c.prepare(
                            """
                            INSERT OR IGNORE INTO users(
                                id, name, avatar_color, preferred_music_provider, theme_mode, accent_color,
                                weight_unit, share_workouts, demo_pip_enabled, created_at, updated_at, updated_at_ms, dirty_sync
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1, ?, ?, ?, 0)
                            """.trimIndent()
                        ).useStmt { s ->
                            s.bindText(1, u.id)
                            s.bindText(2, u.name)
                            s.bindText(3, u.avatarColor)
                            s.bindText(4, u.preferredMusicProvider)
                            s.bindText(5, u.themeMode)
                            s.bindText(6, u.accentColor)
                            s.bindText(7, u.weightUnit)
                            s.bindText(8, seedIso)
                            s.bindText(9, seedIso)
                            s.bindLong(10, seedMs)
                            s.step()
                        }
                    }

                    val tplCount = queryLongUnlocked(c, "SELECT COUNT(*) FROM workout_templates WHERE deleted_at_ms IS NULL")
                    if (tplCount == 0L) {
                        for (t in seed.templates) {
                            val blocks = t.blocks.map { b ->
                                b.copy(items = b.items.map { item ->
                                    item.copy(exerciseId = libraryExerciseId(item.exerciseId) ?: "")
                                })
                            }
                            if (blocks.any { b -> b.items.any { it.exerciseId.isEmpty() } }) continue
                            c.prepare(
                                """
                                INSERT OR IGNORE INTO workout_templates(
                                    id, user_id, name, description, blocks_json, schedule_days_json,
                                    created_at, updated_at, updated_at_ms, dirty_sync
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                                """.trimIndent()
                            ).useStmt { s ->
                                s.bindText(1, t.id)
                                s.bindText(2, t.userId)
                                s.bindText(3, t.name)
                                bindNullableText(s, 4, t.description)
                                s.bindText(5, SwonalJson.encodeToString(blocks))
                                s.bindText(6, SwonalJson.encodeToString(t.scheduleDays))
                                s.bindText(7, seedIso)
                                s.bindText(8, seedIso)
                                s.bindLong(9, seedMs)
                                s.step()
                            }
                        }
                    }

                    for (pr in seed.personalRecords) {
                        val exerciseId = libraryExerciseId(pr.exerciseId) ?: continue
                        c.prepare(
                            """
                            INSERT OR IGNORE INTO personal_records(
                                id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms, dirty_sync
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, 0)
                            """.trimIndent()
                        ).useStmt { s ->
                            s.bindText(1, pr.id)
                            s.bindText(2, pr.userId)
                            s.bindText(3, exerciseId)
                            s.bindDouble(4, pr.oneRepMaxEst)
                            s.bindDouble(5, pr.maxWeightLb)
                            s.bindText(6, seedIso)
                            s.bindLong(7, seedMs)
                            s.step()
                        }
                    }
                }
            }
            report
        }
    }

    /** The library row a demo-seed exercise reference stands for: same id, else the catalog name; live rows first. */
    /**
     * The catalog reconcile in its own savepoint: if it throws, only its writes are rolled back and
     * the error is reported (the repository logs it), so the rest of startup still runs on the
     * exercises the install already has, as the server does.
     */
    private fun reconcileInSavepointUnlocked(
        c: SQLiteConnection,
        catalog: BuiltInExerciseCatalog,
        insertsDirty: Boolean
    ): CatalogReconcileReport {
        c.execSQL("SAVEPOINT catalog_reconcile;")
        return try {
            reconcileExerciseCatalogUnlocked(c, catalog, insertsDirty).also { c.execSQL("RELEASE catalog_reconcile;") }
        } catch (e: Exception) {
            runCatching {
                c.execSQL("ROLLBACK TO catalog_reconcile;")
                c.execSQL("RELEASE catalog_reconcile;")
            }
            CatalogReconcileReport(errors = listOf("reconcile failed: ${e.message ?: e::class.simpleName}"))
        }
    }

    private fun resolveSeedExerciseIdUnlocked(
        c: SQLiteConnection,
        seedId: String,
        catalogName: String?,
        catalogKey: String? = null
    ): String? {
        val byId = c.prepare("SELECT id FROM exercises WHERE id = ?").useStmt { s ->
            s.bindText(1, seedId)
            if (s.step()) s.getText(0) else null
        }
        if (byId != null) return byId
        // The reconcile links an older install's built-ins (own ids, maybe renamed) by catalog key.
        if (catalogKey != null) {
            val byKey = c.prepare(
                "SELECT id FROM exercises WHERE catalog_key = ? ORDER BY deleted_at_ms IS NOT NULL, updated_at_ms DESC LIMIT 1"
            ).useStmt { s ->
                s.bindText(1, catalogKey)
                if (s.step()) s.getText(0) else null
            }
            if (byKey != null) return byKey
        }
        if (catalogName == null) return null
        return c.prepare("SELECT id FROM exercises WHERE name = ? ORDER BY deleted_at_ms IS NOT NULL LIMIT 1").useStmt { s ->
            s.bindText(1, catalogName)
            if (s.step()) s.getText(0) else null
        }
    }

    private fun insertOrIgnoreExerciseUnlocked(c: SQLiteConnection, ex: Exercise, nowMs: Long) {
        c.prepare(
            """
            INSERT OR IGNORE INTO exercises(
                id, name, muscle_group, accessory, recommended_height, recommended_rotation,
                recommended_angle, unilateral, notes, media_url, updated_at_ms, dirty_sync,
                allowed_heights, allowed_rotations, allowed_angles
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, ex.id)
            s.bindText(2, ex.name)
            s.bindText(3, ex.muscleGroup)
            s.bindText(4, ex.accessory)
            s.bindInt(5, ex.recommendedHeight)
            s.bindInt(6, ex.recommendedRotation)
            s.bindInt(7, ex.recommendedAngle)
            s.bindInt(8, if (ex.unilateral) 1 else 0)
            bindNullableText(s, 9, ex.notes)
            bindNullableText(s, 10, ex.mediaUrl)
            s.bindLong(11, nowMs)
            bindAllowedSets(s, 12, ex)
            s.step()
        }
    }

    // --- App Settings ---

    suspend fun getSetting(key: String): String? = withDb { c ->
        c.prepare("SELECT value_json FROM app_settings WHERE key = ?").useStmt { s ->
            s.bindText(1, key)
            if (s.step()) s.getText(0) else null
        }
    }

    suspend fun setSetting(key: String, value: String) = withTx { c -> setSettingUnlocked(c, key, value) }

    /** [setSetting] inside a transaction the caller already holds. */
    internal fun setSettingUnlocked(c: SQLiteConnection, key: String, value: String) {
        val nowMs = System.currentTimeMillis()
        c.prepare(
            """
            INSERT INTO app_settings(key, value_json, updated_at_ms) VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at_ms = excluded.updated_at_ms
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, key)
            s.bindText(2, value)
            s.bindLong(3, nowMs)
            s.step()
        }
    }

    suspend fun deleteSetting(key: String) = withTx { c ->
        c.prepare("DELETE FROM app_settings WHERE key = ?").useStmt { s ->
            s.bindText(1, key)
            s.step()
        }
    }

    // --- Users ---

    suspend fun listUsers(): List<User> = withDb { c ->
        listUsersUnlocked(c)
    }

    internal fun listUsersUnlocked(c: SQLiteConnection): List<User> {
        val out = mutableListOf<User>()
        c.prepare(
            """
            SELECT id, name, avatar_color, preferred_music_provider, theme_mode, accent_color, weight_unit, created_at, updated_at, week_start, updated_at_ms
            FROM users WHERE deleted_at_ms IS NULL ORDER BY created_at ASC
            """.trimIndent()
        ).useStmt { s ->
            while (s.step()) {
                out += readUserFromRow(s)
            }
        }
        return out
    }

    /** The owner of [sessionId] (its `user_id`), or null if there is no such session. */
    suspend fun getSessionOwnerId(sessionId: String): String? = withDb { c ->
        c.prepare("SELECT user_id FROM workout_sessions WHERE id = ?").useStmt { s ->
            s.bindText(1, sessionId)
            if (s.step()) s.getText(0) else null
        }
    }

    suspend fun getUserById(userId: String): User? = withDb { c ->
        c.prepare(
            """
            SELECT id, name, avatar_color, preferred_music_provider, theme_mode, accent_color, weight_unit, created_at, updated_at, week_start, updated_at_ms
            FROM users WHERE id = ? AND deleted_at_ms IS NULL
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, userId)
            if (s.step()) readUserFromRow(s) else null
        }
    }

    suspend fun createUser(
        name: String,
        avatarColor: String = "#3B82F6",
        accentColor: String = "#00F0FF",
        themeMode: String = "dark",
        weightUnit: String = "LB",
        preferredMusicProvider: String = "spotify",
        /** A java.util.Calendar day; null (the default) = none stored, so each device shows its region's. */
        weekStart: Int? = null
    ): User = withTx { c ->
        val id = UUID.randomUUID().toString()
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)
        c.prepare(
            """
            INSERT INTO users(
                id, name, avatar_color, preferred_music_provider, theme_mode, accent_color,
                weight_unit, share_workouts, demo_pip_enabled, created_at, updated_at, updated_at_ms, dirty_sync, week_start
            ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1, ?, ?, ?, 1, ?)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, id)
            s.bindText(2, name)
            s.bindText(3, avatarColor)
            s.bindText(4, preferredMusicProvider)
            s.bindText(5, themeMode)
            s.bindText(6, accentColor)
            s.bindText(7, weightUnit)
            s.bindText(8, nowIso)
            s.bindText(9, nowIso)
            s.bindLong(10, nowMs)
            bindNullableLong(s, 11, weekStart?.toLong())
            s.step()
        }
        User(id, name, avatarColor, preferredMusicProvider, themeMode, accentColor, weightUnit, nowIso, nowIso, weekStart)
    }

    suspend fun updateUser(
        userId: String,
        name: String? = null,
        avatarColor: String? = null,
        accentColor: String? = null,
        themeMode: String? = null,
        weightUnit: String? = null,
        preferredMusicProvider: String? = null,
        weekStart: Int? = null
    ): User? = withTx { c ->
        val existing = c.prepare(
            "SELECT id, name, avatar_color, preferred_music_provider, theme_mode, accent_color, weight_unit, created_at, updated_at, week_start, updated_at_ms FROM users WHERE id = ? AND deleted_at_ms IS NULL"
        ).useStmt { s ->
            s.bindText(1, userId)
            if (s.step()) readUserFromRow(s) else null
        } ?: return@withTx null

        val nowMs = nextUserRevisionUnlocked(c, userId)
        val nowIso = IsoTime.formatUtc(nowMs)
        val updated = existing.copy(
            name = name ?: existing.name,
            avatarColor = avatarColor ?: existing.avatarColor,
            preferredMusicProvider = preferredMusicProvider ?: existing.preferredMusicProvider,
            themeMode = themeMode ?: existing.themeMode,
            accentColor = accentColor ?: existing.accentColor,
            weightUnit = weightUnit ?: existing.weightUnit,
            weekStart = weekStart ?: existing.weekStart,
            updatedAt = nowIso
        )
        c.prepare(
            """
            UPDATE users SET
                name = ?, avatar_color = ?, preferred_music_provider = ?, theme_mode = ?,
                accent_color = ?, weight_unit = ?, updated_at = ?, updated_at_ms = ?, dirty_sync = 1, week_start = ?
            WHERE id = ?
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, updated.name)
            s.bindText(2, updated.avatarColor)
            s.bindText(3, updated.preferredMusicProvider)
            s.bindText(4, updated.themeMode)
            s.bindText(5, updated.accentColor)
            s.bindText(6, updated.weightUnit)
            s.bindText(7, nowIso)
            s.bindLong(8, nowMs)
            bindNullableLong(s, 9, updated.weekStart?.toLong())
            s.bindText(10, userId)
            s.step()
        }
        updated
    }

    /**
     * The revision for the next write to a profile: strictly after the stored one (both
     * `updated_at_ms` and `updated_at`), so two writes in the same millisecond, or after the device
     * clock steps back, still order. A refresh and sync both compare revisions to pick the newer copy.
     */
    internal fun nextUserRevisionUnlocked(c: SQLiteConnection, userId: String): Long {
        val stored = c.prepare("SELECT updated_at_ms, updated_at FROM users WHERE id = ?").useStmt { s ->
            s.bindText(1, userId)
            if (s.step()) maxOf(s.getLong(0), IsoTime.parseUtcMs(s.getText(1), 0L)) else 0L
        }
        return maxOf(System.currentTimeMillis(), stored + 1)
    }

    suspend fun deleteUser(userId: String): Boolean = withTx { c ->
        val count = queryLongUnlocked(c, "SELECT COUNT(*) FROM users WHERE deleted_at_ms IS NULL")
        if (count <= 1L) return@withTx false
        val nowMs = nextUserRevisionUnlocked(c, userId)
        c.prepare("UPDATE users SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ? AND deleted_at_ms IS NULL")
            .useStmt { s ->
                s.bindLong(1, nowMs)
                s.bindLong(2, nowMs)
                s.bindText(3, userId)
                s.step()
            }
        true
    }

    suspend fun getDemoPip(userId: String): Boolean = withDb { c ->
        c.prepare("SELECT demo_pip_enabled FROM users WHERE id = ? AND deleted_at_ms IS NULL").useStmt { s ->
            s.bindText(1, userId)
            if (s.step()) s.getInt(0) != 0 else true
        }
    }

    suspend fun setDemoPip(userId: String, enabled: Boolean): Boolean = withTx { c ->
        val nowMs = nextUserRevisionUnlocked(c, userId)
        c.prepare("UPDATE users SET demo_pip_enabled = ?, updated_at = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ?").useStmt { s ->
            s.bindInt(1, if (enabled) 1 else 0)
            s.bindText(2, IsoTime.formatUtc(nowMs))
            s.bindLong(3, nowMs)
            s.bindText(4, userId)
            s.step()
        }
        enabled
    }

    // --- Exercises ---

    suspend fun listExercises(
        muscleGroup: String? = null,
        accessory: String? = null,
        unilateral: Boolean? = null,
        searchQuery: String? = null
    ): List<Exercise> = withDb { c ->
        val sb = StringBuilder("SELECT $EXERCISE_COLUMNS FROM exercises WHERE deleted_at_ms IS NULL")
        val args = mutableListOf<Any>()
        if (!muscleGroup.isNullOrBlank()) {
            sb.append(" AND muscle_group = ?")
            args += muscleGroup
        }
        if (!accessory.isNullOrBlank()) {
            sb.append(" AND accessory = ?")
            args += accessory
        }
        if (unilateral != null) {
            sb.append(" AND unilateral = ?")
            args += if (unilateral) 1 else 0
        }
        if (!searchQuery.isNullOrBlank()) {
            sb.append(" AND (name LIKE ? COLLATE NOCASE OR muscle_group LIKE ? COLLATE NOCASE)")
            val pattern = "%${searchQuery.trim()}%"
            args += pattern
            args += pattern
        }
        sb.append(" ORDER BY muscle_group ASC, name ASC")

        val out = mutableListOf<Exercise>()
        c.prepare(sb.toString()).useStmt { s ->
            args.forEachIndexed { idx, v ->
                when (v) {
                    is Int -> s.bindInt(idx + 1, v)
                    else -> s.bindText(idx + 1, v.toString())
                }
            }
            while (s.step()) {
                out += readExerciseFromRow(s)
            }
        }
        out
    }

    suspend fun getExerciseById(exerciseId: String): Exercise? = withDb { c ->
        c.prepare(
            "SELECT $EXERCISE_COLUMNS FROM exercises WHERE id = ? AND deleted_at_ms IS NULL"
        ).useStmt { s ->
            s.bindText(1, exerciseId)
            if (s.step()) readExerciseFromRow(s) else null
        }
    }

    suspend fun createExercise(
        name: String,
        muscleGroup: String,
        accessory: String = "HANDLES",
        recommendedHeight: Int = 4,
        recommendedRotation: Int = 2,
        recommendedAngle: Int = 1,
        unilateral: Boolean = false,
        notes: String? = null,
        mediaUrl: String? = null,
        allowedHeights: List<Int> = emptyList(),
        allowedRotations: List<Int> = emptyList(),
        allowedAngles: List<Int> = emptyList(),
        /** Main group first; a non-empty list also sets [muscleGroup]. */
        muscleGroups: List<String>? = null,
        place: String? = null,
        /** Wins over [unilateral] when given (unilateral = sides != together). */
        sides: String? = null,
        tracking: String? = null
    ): Exercise = withTx { c ->
        val id = UUID.randomUUID().toString()
        val nowMs = System.currentTimeMillis()
        // Every field stored explicitly (a NULL would read as "an older writer left it out").
        val groups = ExerciseFields.resolveMuscleGroupsWrite(muscleGroup, muscleGroups, null)
        val primaryGroup = groups.muscleGroup ?: muscleGroup
        val createdSides = ExerciseFields.sidesOrNull(sides) ?: ExerciseFields.defaultSides(unilateral)
        val created = normalizeAllowedSets(
            Exercise(
                id, name, primaryGroup, accessory, recommendedHeight, recommendedRotation, recommendedAngle,
                createdSides != ExerciseFields.SIDES_TOGETHER, notes, mediaUrl,
                allowedHeights, allowedRotations, allowedAngles,
                muscleGroups = groups.muscleGroups ?: listOf(primaryGroup),
                place = ExerciseFields.placeOrNull(place) ?: ExerciseFields.PLACE_TONAL,
                sides = createdSides,
                tracking = ExerciseFields.trackingOrNull(tracking) ?: ExerciseFields.TRACKING_REPS
            )
        )
        c.prepare(
            """
            INSERT INTO exercises(
                id, name, muscle_group, accessory, recommended_height, recommended_rotation,
                recommended_angle, unilateral, notes, media_url, updated_at_ms, dirty_sync,
                allowed_heights, allowed_rotations, allowed_angles,
                muscle_groups, place, sides, tracking
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, id)
            s.bindText(2, name)
            s.bindText(3, created.muscleGroup)
            s.bindText(4, accessory)
            s.bindInt(5, recommendedHeight)
            s.bindInt(6, recommendedRotation)
            s.bindInt(7, recommendedAngle)
            s.bindInt(8, if (created.unilateral) 1 else 0)
            bindNullableText(s, 9, notes)
            bindNullableText(s, 10, mediaUrl)
            s.bindLong(11, nowMs)
            bindAllowedSets(s, 12, created)
            bindExerciseFields(s, 15, created)
            s.step()
        }
        created
    }

    /** Binds muscle_groups, place, sides, tracking from [ex] (explicit values) at [start]..start+3. */
    internal fun bindExerciseFields(s: SQLiteStatement, start: Int, ex: Exercise) {
        s.bindText(start, ExerciseFields.encodeMuscleGroups(ExerciseFields.effectiveMuscleGroups(ex.muscleGroups, ex.muscleGroup)))
        s.bindText(start + 1, ex.place)
        s.bindText(start + 2, ex.sides)
        s.bindText(start + 3, ex.tracking)
    }

    suspend fun updateExercise(
        exerciseId: String,
        name: String? = null,
        muscleGroup: String? = null,
        accessory: String? = null,
        recommendedHeight: Int? = null,
        recommendedRotation: Int? = null,
        recommendedAngle: Int? = null,
        unilateral: Boolean? = null,
        notes: String? = null,
        /** True: [notes] replaces the stored notes, null included. False: null [notes] keeps them. */
        updateNotes: Boolean = false,
        mediaUrl: String? = null,
        updateMediaUrl: Boolean = false,
        allowedHeights: List<Int>? = null,
        allowedRotations: List<Int>? = null,
        allowedAngles: List<Int>? = null,
        /** Main group first; a non-empty list also sets the muscle group. Null = keep. */
        muscleGroups: List<String>? = null,
        place: String? = null,
        /** Wins over [unilateral] when given. Null = keep. */
        sides: String? = null,
        tracking: String? = null
    ): Exercise? = withTx { c ->
        val (existing, stored) = c.prepare(
            "SELECT $EXERCISE_COLUMNS FROM exercises WHERE id = ? AND deleted_at_ms IS NULL"
        ).useStmt { s ->
            s.bindText(1, exerciseId)
            if (s.step()) readExerciseFromRow(s) to readStoredExerciseFields(s, 15) else null
        } ?: return@withTx null

        // The given fields win, keeping muscle_group = muscle_groups[0] and unilateral = sides != together.
        // A field the request leaves out keeps its stored value, also when that is unset: an unset field
        // may have been dropped by an older peer while another engine still holds its value, and storing
        // the default here would send it there with this edit's newer stamp.
        val groups = ExerciseFields.resolveMuscleGroupsWrite(muscleGroup, muscleGroups, stored.muscleGroups)
        val nextGroup = groups.muscleGroup ?: existing.muscleGroup
        val sidesWrite = ExerciseFields.resolveSidesWrite(sides, unilateral, stored.sides)
        val nextUnilateral = sidesWrite.unilateral ?: existing.unilateral
        val nextSides = sidesWrite.sides ?: ExerciseFields.effectiveSides(stored.sides, nextUnilateral)
        val nextStored = StoredExerciseFields(
            muscleGroups = groups.muscleGroups ?: stored.muscleGroups,
            place = ExerciseFields.placeOrNull(place) ?: stored.place,
            sides = sidesWrite.sides ?: stored.sides,
            tracking = ExerciseFields.trackingOrNull(tracking) ?: stored.tracking
        )
        val next = normalizeAllowedSets(existing.copy(
            name = name ?: existing.name,
            muscleGroup = nextGroup,
            accessory = accessory ?: existing.accessory,
            recommendedHeight = recommendedHeight ?: existing.recommendedHeight,
            recommendedRotation = recommendedRotation ?: existing.recommendedRotation,
            recommendedAngle = recommendedAngle ?: existing.recommendedAngle,
            unilateral = nextSides != ExerciseFields.SIDES_TOGETHER,
            notes = if (updateNotes) notes else (notes ?: existing.notes),
            mediaUrl = if (updateMediaUrl) mediaUrl else (mediaUrl ?: existing.mediaUrl),
            allowedHeights = allowedHeights ?: existing.allowedHeights,
            allowedRotations = allowedRotations ?: existing.allowedRotations,
            allowedAngles = allowedAngles ?: existing.allowedAngles,
            muscleGroups = groups.muscleGroups ?: ExerciseFields.effectiveMuscleGroups(stored.muscleGroups, nextGroup),
            place = ExerciseFields.placeOrNull(place) ?: existing.place,
            sides = nextSides,
            tracking = ExerciseFields.trackingOrNull(tracking) ?: existing.tracking
        ))
        val nowMs = System.currentTimeMillis()
        c.prepare(
            """
            UPDATE exercises SET
                name = ?, muscle_group = ?, accessory = ?, recommended_height = ?, recommended_rotation = ?,
                recommended_angle = ?, unilateral = ?, notes = ?, media_url = ?, updated_at_ms = ?, dirty_sync = 1,
                allowed_heights = ?, allowed_rotations = ?, allowed_angles = ?,
                muscle_groups = ?, place = ?, sides = ?, tracking = ?
            WHERE id = ?
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, next.name)
            s.bindText(2, next.muscleGroup)
            s.bindText(3, next.accessory)
            s.bindInt(4, next.recommendedHeight)
            s.bindInt(5, next.recommendedRotation)
            s.bindInt(6, next.recommendedAngle)
            s.bindInt(7, if (next.unilateral) 1 else 0)
            bindNullableText(s, 8, next.notes)
            bindNullableText(s, 9, next.mediaUrl)
            s.bindLong(10, nowMs)
            bindAllowedSets(s, 11, next)
            bindNullableText(s, 14, nextStored.muscleGroups?.let { ExerciseFields.encodeMuscleGroups(it) })
            bindNullableText(s, 15, nextStored.place)
            bindNullableText(s, 16, nextStored.sides)
            bindNullableText(s, 17, nextStored.tracking)
            s.bindText(18, exerciseId)
            s.step()
        }
        next
    }

    /**
     * Soft-deletes the exercise unless logged sets, a live routine or the queued workout
     * use it. [queuedWorkout] is read inside the transaction (it lives in memory).
     */
    suspend fun deleteExerciseIfUnused(
        exerciseId: String,
        queuedWorkout: () -> QueuedWorkoutPayload? = { null }
    ): Result<Unit> = withTx { c ->
        val usage = c.prepare("SELECT COUNT(*) FROM set_logs WHERE exercise_id = ?").useStmt { s ->
            s.bindText(1, exerciseId)
            if (s.step()) s.getLong(0) else 0L
        }
        if (usage > 0L) {
            return@withTx Result.failure(IllegalStateException("Cannot delete exercise with $usage logged sets."))
        }
        // Routines reference exercises by id; deleting one would silently drop that step.
        val usedBy = listTemplatesUnlocked(c)
            .filter { t -> templateUsesExercise(t, exerciseId) }
            .map { it.name }
            .sorted()
        if (usedBy.isNotEmpty()) {
            val names = usedBy.joinToString(", ") { "\"$it\"" }
            val (noun, ref) = if (usedBy.size == 1) "routine" to "that routine" else "routines" to "those routines"
            return@withTx Result.failure(
                IllegalStateException("Cannot delete exercise: used by $noun $names. Remove it from $ref first.")
            )
        }
        // A queued workout carries its own copy of the blocks, so it can still use the
        // exercise after its routine is edited or deleted.
        val queued = queuedWorkout()
        if (queued != null && queued.blocks.any { b -> b.items.any { it.exerciseId == exerciseId } }) {
            val name = queued.templateName.takeIf { it.isNotBlank() }?.let { " \"$it\"" }.orEmpty()
            return@withTx Result.failure(
                IllegalStateException("Cannot delete exercise: used by the queued workout$name. Start or dismiss it first.")
            )
        }
        val nowMs = System.currentTimeMillis()
        c.prepare("UPDATE exercises SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ?").useStmt { s ->
            s.bindLong(1, nowMs)
            s.bindLong(2, nowMs)
            s.bindText(3, exerciseId)
            s.step()
        }
        Result.success(Unit)
    }

    // --- Workout Templates ---

    /**
     * Live (not deleted) routines with archivedAt and lastCompletedAt. [archived] defaults to all,
     * as before archiving existed (the UI filters); [sort] defaults to newest created first.
     */
    suspend fun listTemplates(
        userId: String? = null,
        archived: ArchivedFilter = ArchivedFilter.INCLUDE,
        sort: RoutineSort = RoutineSort.NEWEST
    ): List<WorkoutTemplate> = withDb { c ->
        RoutineListOrder.sort(RoutineListOrder.filter(listTemplatesUnlocked(c, userId), archived), sort)
    }

    internal fun listTemplatesUnlocked(c: SQLiteConnection, userId: String? = null): List<WorkoutTemplate> {
        val sql = buildString {
            append("SELECT $TEMPLATE_COLUMNS, $LAST_COMPLETED_COLUMN ")
            append("FROM workout_templates wt WHERE wt.deleted_at_ms IS NULL")
            if (!userId.isNullOrBlank()) append(" AND wt.user_id = ?")
            append(" ORDER BY wt.created_at DESC")
        }
        val out = mutableListOf<WorkoutTemplate>()
        c.prepare(sql).useStmt { s ->
            if (!userId.isNullOrBlank()) s.bindText(1, userId)
            while (s.step()) {
                out += readTemplateFromRow(s).copy(lastCompletedAt = getNullableText(s, TEMPLATE_COLUMN_COUNT))
            }
        }
        return out
    }

    /**
     * A live routine with its lastCompletedAt, as [listTemplatesUnlocked] reads it. The edit and
     * archive results come from here too, so a caller that puts one back in the list (a schedule
     * change, the embedded API's reply) keeps its "Recently done" time.
     */
    private fun liveTemplateUnlocked(c: SQLiteConnection, templateId: String): WorkoutTemplate? =
        c.prepare(
            "SELECT $TEMPLATE_COLUMNS, $LAST_COMPLETED_COLUMN FROM workout_templates wt WHERE wt.id = ? AND wt.deleted_at_ms IS NULL"
        ).useStmt { s ->
            s.bindText(1, templateId)
            if (s.step()) readTemplateFromRow(s).copy(lastCompletedAt = getNullableText(s, TEMPLATE_COLUMN_COUNT)) else null
        }

    /** A live routine, archived or not (an archived routine can still be started and queued). */
    suspend fun getTemplateById(templateId: String): WorkoutTemplate? = withDb { c ->
        liveTemplateUnlocked(c, templateId)
    }

    suspend fun createTemplate(
        userId: String,
        name: String,
        description: String?,
        blocks: List<WorkoutBlock>,
        scheduleDays: List<Int> = emptyList(),
        idOverride: String? = null,
        requireKnownExercises: Boolean = false,
        sharedExercises: Map<String, SharedExerciseRef>? = null
    ): WorkoutTemplate = withTx { c ->
        // A shared routine: match its exercises to this library (or refuse) in the same transaction.
        val finalBlocks = if (sharedExercises != null) resolveSharedExercisesUnlocked(c, blocks, sharedExercises) else blocks
        if (requireKnownExercises) requireKnownExercisesUnlocked(c, finalBlocks)
        val id = idOverride ?: UUID.randomUUID().toString()
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)
        val blocksJson = SwonalJson.encodeToString(finalBlocks)
        val cleanDays = scheduleDays.filter { it in 0..6 }.distinct().sorted()
        val daysJson = SwonalJson.encodeToString(cleanDays)
        insertTemplateUnlocked(c, id, userId, name, description, blocksJson, daysJson, nowMs, nowIso)
        WorkoutTemplate(id, userId, name, description, blocksJson, finalBlocks, cleanDays, nowIso, nowIso)
    }

    /**
     * Inserts a new routine row as given, marked for sync (`dirty_sync = 1`), not archived. Callers
     * have already validated it; [blocksJson] and [daysJson] are stored as they are.
     */
    private fun insertTemplateUnlocked(
        c: SQLiteConnection,
        id: String,
        userId: String,
        name: String,
        description: String?,
        blocksJson: String,
        daysJson: String,
        nowMs: Long,
        nowIso: String
    ) {
        c.prepare(
            """
            INSERT INTO workout_templates(
                id, user_id, name, description, blocks_json, schedule_days_json, created_at, updated_at, updated_at_ms, dirty_sync
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, id)
            s.bindText(2, userId)
            s.bindText(3, name)
            bindNullableText(s, 4, description)
            s.bindText(5, blocksJson)
            s.bindText(6, daysJson)
            s.bindText(7, nowIso)
            s.bindText(8, nowIso)
            s.bindLong(9, nowMs)
            s.step()
        }
    }

    /**
     * Copies a live routine (archived or not) to the lifter [targetUserId], or duplicates it when
     * that is its own lifter. The copy is a new routine: the same name ([RoutineCopy.copyName] adds
     * [RoutineCopy.DUPLICATE_SUFFIX] for a duplicate and shortens a name past the sync limit) and
     * description, and `blocks_json` stored verbatim, so weights (canonical lb), modes, accessories
     * and AUTO flags are unchanged whatever the target lifter's unit. It is not scheduled, not
     * archived, has no history, and is marked for sync. Everything is checked and inserted in one
     * transaction.
     *
     * Null (nothing inserted) when the routine is missing or deleted, or the target lifter is.
     * Throws [IllegalArgumentException] when the routine has no steps (no block with an exercise in
     * it, or blocks that can't be read), and [UnknownExerciseException] when a step uses a missing
     * or deleted exercise.
     */
    suspend fun copyTemplate(templateId: String, targetUserId: String): WorkoutTemplate? = withTx { c ->
        val source = liveTemplateUnlocked(c, templateId) ?: return@withTx null
        if (!liveUserExistsUnlocked(c, targetUserId)) return@withTx null
        // readTemplateFromRow decodes unreadable blocks_json as no blocks.
        require(source.blocks.any { it.items.isNotEmpty() }) { "Routine has no steps to copy" }
        requireKnownExercisesUnlocked(c, source.blocks)
        val id = UUID.randomUUID().toString()
        val name = RoutineCopy.copyName(source.name, sameLifter = targetUserId == source.userId)
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)
        // No schedule, encoded as createTemplate stores an empty one.
        val noDaysJson = SwonalJson.encodeToString(emptyList<Int>())
        insertTemplateUnlocked(c, id, targetUserId, name, source.description, source.blocksJson, noDaysJson, nowMs, nowIso)
        WorkoutTemplate(id, targetUserId, name, source.description, source.blocksJson, source.blocks, emptyList(), nowIso, nowIso)
    }

    /** Whether [userId] is a lifter that isn't deleted. */
    private fun liveUserExistsUnlocked(c: SQLiteConnection, userId: String): Boolean =
        c.prepare("SELECT 1 FROM users WHERE id = ? AND deleted_at_ms IS NULL").useStmt { s ->
            s.bindText(1, userId)
            s.step()
        }

    suspend fun updateTemplate(
        templateId: String,
        name: String? = null,
        description: String? = null,
        blocks: List<WorkoutBlock>? = null,
        scheduleDays: List<Int>? = null,
        requireKnownExercises: Boolean = false
    ): WorkoutTemplate? = withTx { c ->
        if (requireKnownExercises && blocks != null) requireKnownExercisesUnlocked(c, blocks)
        val existing = liveTemplateUnlocked(c, templateId) ?: return@withTx null

        val nextBlocks = blocks ?: existing.blocks
        val nextBlocksJson = if (blocks != null) SwonalJson.encodeToString(blocks) else existing.blocksJson
        val nextDays = scheduleDays?.filter { it in 0..6 }?.distinct()?.sorted() ?: existing.scheduleDays
        val nextDaysJson = SwonalJson.encodeToString(nextDays)
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)

        val updated = existing.copy(
            name = name ?: existing.name,
            description = description ?: existing.description,
            blocksJson = nextBlocksJson,
            blocks = nextBlocks,
            scheduleDays = nextDays,
            updatedAt = nowIso
        )
        c.prepare(
            """
            UPDATE workout_templates SET
                name = ?, description = ?, blocks_json = ?, schedule_days_json = ?, updated_at = ?, updated_at_ms = ?, dirty_sync = 1
            WHERE id = ?
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, updated.name)
            bindNullableText(s, 2, updated.description)
            s.bindText(3, updated.blocksJson)
            s.bindText(4, nextDaysJson)
            s.bindText(5, nowIso)
            s.bindLong(6, nowMs)
            s.bindText(7, templateId)
            s.step()
        }
        updated
    }

    /**
     * Throws [UnknownExerciseException] (an IllegalArgumentException) if any block item references
     * a missing or soft-deleted exercise. One `IN (...)` query, run inside the caller's write
     * transaction so an exercise can't be deleted between the check and the insert/update.
     */
    internal fun requireKnownExercisesUnlocked(
        c: SQLiteConnection,
        blocks: List<WorkoutBlock>,
        prefix: String = UnknownExerciseException.DEFAULT_PREFIX
    ) {
        val missing = unknownExerciseIdsUnlocked(c, SharedRoutineExercises.exerciseIds(blocks))
        if (missing.isNotEmpty()) throw UnknownExerciseException(missing.map { MissingExercise(it) }, prefix)
    }

    /** Same check outside a write, e.g. before queueing a stored routine. */
    suspend fun requireKnownExercises(blocks: List<WorkoutBlock>, prefix: String) = withDb { c ->
        requireKnownExercisesUnlocked(c, blocks, prefix)
    }

    private fun unknownExerciseIdsUnlocked(c: SQLiteConnection, ids: List<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val found = HashSet<String>()
        val placeholders = ids.joinToString(",") { "?" }
        c.prepare("SELECT id FROM exercises WHERE id IN ($placeholders) AND deleted_at_ms IS NULL").useStmt { s ->
            ids.forEachIndexed { idx, id -> s.bindText(idx + 1, id) }
            while (s.step()) found += s.getText(0)
        }
        return ids.filterNot { it in found }
    }

    /**
     * Resolves a shared routine's exercises against this library (rules on [SharedExerciseRef]):
     * known id, else name match, else [UnknownExerciseException] listing name and id. Returns the
     * blocks with matched ids rewritten.
     */
    internal fun resolveSharedExercisesUnlocked(
        c: SQLiteConnection,
        blocks: List<WorkoutBlock>,
        refs: Map<String, SharedExerciseRef>
    ): List<WorkoutBlock> {
        val unknown = unknownExerciseIdsUnlocked(c, SharedRoutineExercises.exerciseIds(blocks))
        if (unknown.isEmpty()) return blocks
        val library = if (unknown.any { it in refs }) {
            c.prepare("SELECT id, name FROM exercises WHERE deleted_at_ms IS NULL").useStmt { s ->
                val out = ArrayList<ExerciseName>()
                while (s.step()) out += ExerciseName(s.getText(0), s.getText(1))
                out
            }
        } else {
            emptyList()
        }
        val remap = HashMap<String, String>()
        val missing = ArrayList<MissingExercise>()
        for (id in unknown) {
            val ref = refs[id]
            val match = ref?.let { SharedRoutineExercises.pickByName(library, it.name) }
            if (match != null) remap[id] = match.id else missing += MissingExercise(id, ref?.name)
        }
        if (missing.isNotEmpty()) throw UnknownExerciseException(missing, UnknownExerciseException.IMPORT_PREFIX)
        return SharedRoutineExercises.rewriteIds(blocks, remap)
    }

    /** Share-payload entries for these ids, in the given order; deleted exercises included (names still help). */
    suspend fun getSharedExerciseRefs(ids: List<String>): List<SharedExerciseRef> = withDb { c ->
        if (ids.isEmpty()) return@withDb emptyList()
        val byId = HashMap<String, SharedExerciseRef>()
        val placeholders = ids.joinToString(",") { "?" }
        c.prepare("SELECT id, name, muscle_group, accessory FROM exercises WHERE id IN ($placeholders)").useStmt { s ->
            ids.forEachIndexed { idx, id -> s.bindText(idx + 1, id) }
            while (s.step()) {
                val ref = SharedExerciseRef(s.getText(0), s.getText(1), s.getText(2), s.getText(3))
                byId[ref.id] = ref
            }
        }
        ids.mapNotNull { byId[it] }
    }

    /**
     * Archives ([archived] true) or restores a live routine: archived ones leave the main list but
     * keep their history, schedule and blocks. Already in that state = returned unchanged (an
     * archive keeps its first time). A real change is marked for sync like any edit. Null when the
     * routine doesn't exist or was deleted.
     */
    suspend fun setTemplateArchived(templateId: String, archived: Boolean): WorkoutTemplate? = withTx { c ->
        val existing = liveTemplateUnlocked(c, templateId) ?: return@withTx null
        if ((existing.archivedAt != null) == archived) return@withTx existing
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)
        c.prepare(
            "UPDATE workout_templates SET archived_at_ms = ?, updated_at = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ?"
        ).useStmt { s ->
            if (archived) s.bindLong(1, nowMs) else s.bindNull(1)
            s.bindText(2, nowIso)
            s.bindLong(3, nowMs)
            s.bindText(4, templateId)
            s.step()
        }
        existing.copy(archivedAt = if (archived) nowIso else null, updatedAt = nowIso)
    }

    suspend fun deleteTemplate(templateId: String): Boolean = withTx { c ->
        val nowMs = System.currentTimeMillis()
        c.prepare("UPDATE workout_templates SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ? AND deleted_at_ms IS NULL")
            .useStmt { s ->
                s.bindLong(1, nowMs)
                s.bindLong(2, nowMs)
                s.bindText(3, templateId)
                s.step()
            }
        true
    }

    // --- Sessions, Set Logs, PRs & Overload ---

    /**
     * Saves a new, empty session for [userId]. [dirty] false saves it as a prepared session (a
     * start that may still be refused): not marked for sync and with `prepared = 1`, written in the
     * same INSERT. [listSessions] and the restore bundle leave a prepared session out, and a sync
     * push never exports it. It stays prepared until [markSessionDirty] admits it once the start
     * applies, its first set or finish admits it, or [discardPreparedSession] drops it. One left
     * by a run that stopped in between is resolved on this database's next first open.
     */
    suspend fun createSession(userId: String, templateId: String?, dirty: Boolean = true): WorkoutSession =
        insertSession(UUID.randomUUID().toString(), userId, templateId, dirty)

    private suspend fun insertSession(id: String, userId: String, templateId: String?, dirty: Boolean): WorkoutSession = withTx { c ->
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)
        val resolvedTemplateId = if (!templateId.isNullOrBlank()) {
            val found = c.prepare("SELECT name FROM workout_templates WHERE id = ? AND deleted_at_ms IS NULL").useStmt { s ->
                s.bindText(1, templateId)
                if (s.step()) s.getText(0) else null
            }
            if (found != null) templateId to found else null to null
        } else {
            null to null
        }
        val effectiveTemplateId = resolvedTemplateId.first
        val tplName = resolvedTemplateId.second
        c.prepare(
            """
            INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms, dirty_sync, prepared)
            VALUES (?, ?, ?, ?, NULL, 0.0, ?, ?, ?)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, id)
            s.bindText(2, userId)
            bindNullableText(s, 3, effectiveTemplateId)
            s.bindText(4, nowIso)
            s.bindLong(5, nowMs)
            s.bindLong(6, if (dirty) 1L else 0L)
            s.bindLong(7, if (dirty) 0L else 1L)
            s.step()
        }
        WorkoutSession(
            id = id,
            userId = userId,
            templateId = effectiveTemplateId,
            startedAt = nowIso,
            completedAt = null,
            totalVolume = 0.0,
            template = tplName?.let { SessionTemplateSummary(it) },
            setLogs = emptyList()
        )
    }

    /**
     * Lists sessions, newest first. A prepared session whose start is not yet admitted
     * (`prepared = 1`, see [createSession]) is left out in SQL, before LIMIT, so a page still
     * fills to [limit].
     */
    suspend fun listSessions(userId: String? = null, limit: Int = 25): List<WorkoutSession> = withDb { c ->
        val sql = buildString {
            append(
                """
                SELECT ws.id, ws.user_id, ws.template_id, ws.started_at, ws.completed_at, $LIVE_SESSION_VOLUME_SQL, wt.name, ws.heart_rate_summary_json
                FROM workout_sessions ws
                LEFT JOIN workout_templates wt ON wt.id = ws.template_id
                """.trimIndent()
            )
            val where = mutableListOf("ws.deleted_at_ms IS NULL", "ws.prepared = 0")
            if (!userId.isNullOrBlank()) where += "ws.user_id = ?"
            append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY ws.started_at DESC LIMIT ?")
        }
        val rows = mutableListOf<WorkoutSession>()
        c.prepare(sql).useStmt { s ->
            var idx = 1
            if (!userId.isNullOrBlank()) s.bindText(idx++, userId)
            s.bindInt(idx, limit.coerceIn(1, 500))
            while (s.step()) {
                val sessId = s.getText(0)
                val uid = s.getText(1)
                val tplId = getNullableText(s, 2)
                val startedAt = s.getText(3)
                val completedAt = getNullableText(s, 4)
                val totalVol = s.getDouble(5)
                val tplName = getNullableText(s, 6)
                val hrSummary = getNullableText(s, 7)?.let {
                    runCatching { SwonalJson.decodeFromString<HeartRateSummary>(it) }.getOrNull()
                }
                rows += WorkoutSession(
                    id = sessId,
                    userId = uid,
                    templateId = tplId,
                    startedAt = startedAt,
                    completedAt = completedAt,
                    totalVolume = totalVol,
                    template = tplName?.let { SessionTemplateSummary(it) },
                    setLogs = emptyList(),
                    heartRateSummary = hrSummary
                )
            }
        }
        rows.map { sess -> sess.copy(setLogs = listSetLogsForSessionUnlocked(c, sess.id)) }
    }

    /**
     * Whether [sessionId] is still an open workout: neither completed nor deleted. A session with no
     * row reads as open, so a caller that would put it back as active still does.
     */
    suspend fun isSessionOpen(sessionId: String): Boolean = withDb { c ->
        c.prepare("SELECT completed_at IS NULL AND deleted_at_ms IS NULL FROM workout_sessions WHERE id = ?").useStmt { s ->
            s.bindText(1, sessionId)
            if (s.step()) s.getLong(0) != 0L else true
        }
    }

    suspend fun getSessionWithLogs(sessionId: String): WorkoutSession? = withDb { c ->
        val sess = c.prepare(
            """
            SELECT ws.id, ws.user_id, ws.template_id, ws.started_at, ws.completed_at, $LIVE_SESSION_VOLUME_SQL, wt.name, ws.heart_rate_summary_json
            FROM workout_sessions ws
            LEFT JOIN workout_templates wt ON wt.id = ws.template_id
            WHERE ws.id = ? AND ws.deleted_at_ms IS NULL
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sessionId)
            if (s.step()) {
                val tplName = getNullableText(s, 6)
                val hrSummary = getNullableText(s, 7)?.let {
                    runCatching { SwonalJson.decodeFromString<HeartRateSummary>(it) }.getOrNull()
                }
                WorkoutSession(
                    id = s.getText(0),
                    userId = s.getText(1),
                    templateId = getNullableText(s, 2),
                    startedAt = s.getText(3),
                    completedAt = getNullableText(s, 4),
                    totalVolume = s.getDouble(5),
                    template = tplName?.let { SessionTemplateSummary(it) },
                    setLogs = emptyList(),
                    heartRateSummary = hrSummary
                )
            } else {
                null
            }
        } ?: return@withDb null
        sess.copy(setLogs = listSetLogsForSessionUnlocked(c, sessionId))
    }

    internal fun listSetLogsForSessionUnlocked(c: SQLiteConnection, sessionId: String): List<SetLog> {
        val out = mutableListOf<SetLog>()
        c.prepare(
            """
            SELECT sl.id, sl.session_id, COALESCE(sl.user_id, ws.user_id), sl.exercise_id, sl.set_number, sl.mode, sl.modifier_pct,
                   sl.weight_lb, sl.reps_completed, sl.volume_lb, sl.rpe, sl.timestamp,
                   ex.name, ex.muscle_group, ex.accessory,
                   sl.target_reps, sl.target_weight_lb, sl.block_index, sl.step_index
            FROM set_logs sl
            JOIN workout_sessions ws ON ws.id = sl.session_id
            LEFT JOIN exercises ex ON ex.id = sl.exercise_id
            WHERE sl.session_id = ? AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
            ORDER BY sl.timestamp ASC
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sessionId)
            while (s.step()) {
                val exName = getNullableText(s, 12)
                val exMuscle = getNullableText(s, 13)
                val exAcc = getNullableText(s, 14)
                val ts = s.getText(11)
                val plan = readSetPlan(s, 15)
                out += SetLog(
                    id = s.getText(0),
                    sessionId = s.getText(1),
                    userId = s.getText(2),
                    exerciseId = s.getText(3),
                    setNumber = s.getInt(4),
                    mode = s.getText(5),
                    modifierPct = s.getInt(6),
                    weightLb = s.getDouble(7),
                    repsCompleted = s.getInt(8),
                    volumeLb = s.getDouble(9),
                    rpe = if (s.isNull(10)) null else s.getDouble(10),
                    targetReps = plan.targetReps,
                    targetWeightLb = plan.targetWeightLb,
                    blockIndex = plan.blockIndex,
                    stepIndex = plan.stepIndex,
                    timestamp = ts,
                    createdAt = ts,
                    exercise = exName?.let {
                        SetLogExerciseSummary(it, exMuscle ?: "", exAcc ?: "HANDLES")
                    }
                )
            }
        }
        return out
    }

    /**
     * [newPr]: the set wrote a `pr` event to the PR log. [firstTime]: the lifter's first counted set
     * of this exercise (a `first` event, not a PR). [previousBest]: the best the set beat, if any.
     */
    data class DbLoggedSetOutcome(
        val setLog: SetLog,
        val newPr: Boolean,
        val totalVolume: Double,
        val firstTime: Boolean = false,
        val previousBest: PrRule.Best? = null
    )

    /** The clock that stamps a logged set; tests set it so sets log in a known order. */
    @Volatile
    internal var setLogClockMs: () -> Long = { System.currentTimeMillis() }

    suspend fun insertSetAndEvaluatePr(
        sessionId: String,
        /** The set's lifter; null means the session owner. */
        lifterUserId: String?,
        exerciseId: String,
        setNumber: Int,
        mode: String,
        modifierPct: Int,
        weightLb: Double,
        repsCompleted: Int,
        volumeLb: Double,
        rpe: Double?,
        oneRepMaxEst: Double,
        plan: SetPlan = SetPlan.NONE
    ): DbLoggedSetOutcome? = withTx { c ->
        // A deleted workout takes no new sets (a stale session id), so it can't log a PR either.
        val sessionOwner = c.prepare("SELECT user_id FROM workout_sessions WHERE id = ? AND deleted_at_ms IS NULL").useStmt { s ->
            s.bindText(1, sessionId)
            if (s.step()) s.getText(0) else null
        } ?: return@withTx null
        val effectiveUserId = lifterUserId ?: sessionOwner

        val nowMs = setLogClockMs()
        val nowIso = IsoTime.formatUtc(nowMs)
        val setId = UUID.randomUUID().toString()

        c.prepare(
            """
            INSERT INTO set_logs(
                id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb,
                reps_completed, volume_lb, rpe, timestamp, updated_at_ms, dirty_sync, user_id,
                target_reps, target_weight_lb, block_index, step_index
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, setId)
            s.bindText(2, sessionId)
            s.bindText(3, exerciseId)
            s.bindInt(4, setNumber)
            s.bindText(5, mode)
            s.bindInt(6, modifierPct)
            s.bindDouble(7, weightLb)
            s.bindInt(8, repsCompleted)
            s.bindDouble(9, volumeLb)
            if (rpe != null) s.bindDouble(10, rpe) else s.bindNull(10)
            s.bindText(11, nowIso)
            s.bindLong(12, nowMs)
            s.bindText(13, effectiveUserId)
            bindSetPlan(s, 14, plan)
            s.step()
        }

        // Recompute authoritative session total_volume from the live sets to stay drift-free
        val newTotalVolume = c.prepare("SELECT COALESCE(SUM(volume_lb), 0.0) FROM set_logs WHERE session_id = ? AND deleted_at_ms IS NULL").useStmt { s ->
            s.bindText(1, sessionId)
            if (s.step()) kotlin.math.round(s.getDouble(0) * 10.0) / 10.0 else volumeLb
        }

        // The revision never moves back, even with the clock behind a stamp a pull left (history sync).
        c.prepare("UPDATE workout_sessions SET total_volume = ?, updated_at_ms = MAX(?, updated_at_ms + 1), dirty_sync = 1, prepared = 0 WHERE id = ?").useStmt { s ->
            s.bindDouble(1, newTotalVolume)
            s.bindLong(2, nowMs)
            s.bindText(3, sessionId)
            s.step()
        }

        val prOutcome = PrLog.recordUnlocked(
            c,
            PrLog.LoggedSet(setId, sessionId, effectiveUserId, exerciseId, mode, modifierPct, weightLb, repsCompleted, nowIso)
        )

        // The synced single-best record (overload hint, partner start weight, server) keeps its own
        // rule. A set with no completed reps can't set a record.
        val existingPr = getPrForExerciseUnlocked(c, effectiveUserId, exerciseId)
        val raisesRecord = repsCompleted >= 1 && (
            existingPr == null ||
                weightLb > existingPr.maxWeightLb ||
                oneRepMaxEst > existingPr.oneRepMaxEst
            )

        if (raisesRecord) {
            val nextMaxW = maxOf(weightLb, existingPr?.maxWeightLb ?: 0.0)
            val next1Rm = maxOf(oneRepMaxEst, existingPr?.oneRepMaxEst ?: 0.0)
            val prId = existingPr?.id ?: UUID.randomUUID().toString()
            c.prepare(
                """
                INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms, dirty_sync)
                VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT(user_id, exercise_id) DO UPDATE SET
                    one_rep_max_est = MAX(personal_records.one_rep_max_est, excluded.one_rep_max_est),
                    max_weight_lb = MAX(personal_records.max_weight_lb, excluded.max_weight_lb),
                    updated_at = excluded.updated_at,
                    updated_at_ms = excluded.updated_at_ms,
                    dirty_sync = 1
                """.trimIndent()
            ).useStmt { s ->
                s.bindText(1, prId)
                s.bindText(2, effectiveUserId)
                s.bindText(3, exerciseId)
                s.bindDouble(4, next1Rm)
                s.bindDouble(5, nextMaxW)
                s.bindText(6, nowIso)
                s.bindLong(7, nowMs)
                s.step()
            }
        }

        val setLog = SetLog(
            id = setId,
            sessionId = sessionId,
            userId = effectiveUserId,
            exerciseId = exerciseId,
            setNumber = setNumber,
            mode = mode,
            modifierPct = modifierPct,
            weightLb = weightLb,
            repsCompleted = repsCompleted,
            volumeLb = volumeLb,
            rpe = rpe,
            targetReps = plan.targetReps,
            targetWeightLb = plan.targetWeightLb,
            blockIndex = plan.blockIndex,
            stepIndex = plan.stepIndex,
            timestamp = nowIso,
            createdAt = nowIso
        )
        DbLoggedSetOutcome(
            setLog = setLog,
            newPr = prOutcome.kind == PrLog.KIND_PR,
            totalVolume = newTotalVolume,
            firstTime = prOutcome.kind == PrLog.KIND_FIRST,
            previousBest = prOutcome.previous?.takeIf { prOutcome.kind == PrLog.KIND_PR }
        )
    }

    /**
     * Removes session [sessionId] if it holds no sets and hasn't been synced yet (dirty_sync = 1).
     * For a workout start that never applied: no event, no sync, nothing in history. A row that
     * already synced, that a set reached, or that a finish completed (a Finish that landed while a
     * log was about to drop the session it made: the workout summary shows it), is left as it is.
     */
    suspend fun discardUnusedSession(sessionId: String) = withTx { c ->
        c.prepare(
            """
            DELETE FROM workout_sessions
            WHERE id = ? AND dirty_sync = 1 AND completed_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM set_logs WHERE session_id = ?)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sessionId)
            s.bindText(2, sessionId)
            s.step()
        }
        Unit
    }

    /**
     * Removes a prepared session [sessionId] (saved with `createSession(dirty = false)`) whose start
     * was refused, if it is still prepared, not marked for sync and holds no sets. Such a row was
     * never exported, so it is gone from History and from sync alike. A prepared row that survives
     * the delete (it holds a set) is admitted and marked for sync instead. A row that is no longer
     * prepared is left as it is. One transaction: if it fails, the row stays prepared (hidden, not
     * exported) and the next startup sweep resolves it.
     */
    suspend fun discardPreparedSession(sessionId: String) = withTx { c ->
        beforePreparedDiscardForTest?.invoke()
        c.prepare(
            """
            DELETE FROM workout_sessions
            WHERE id = ? AND prepared = 1 AND dirty_sync = 0
              AND NOT EXISTS (SELECT 1 FROM set_logs WHERE session_id = ?)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sessionId)
            s.bindText(2, sessionId)
            s.step()
        }
        c.prepare("UPDATE workout_sessions SET prepared = 0, dirty_sync = 1, updated_at_ms = ? WHERE id = ? AND prepared = 1").useStmt { s ->
            s.bindLong(1, System.currentTimeMillis())
            s.bindText(2, sessionId)
            s.step()
        }
        Unit
    }

    /**
     * Admits session [sessionId] (a prepared session once its start applied): marks it for the next
     * sync push and clears `prepared`, in one UPDATE, so [listSessions] shows it. If this fails the
     * row stays prepared; its first set or finish admits it, or the next startup sweep drops it.
     */
    suspend fun markSessionDirty(sessionId: String) = withTx { c ->
        beforeMarkSessionDirtyForTest?.invoke()
        c.prepare("UPDATE workout_sessions SET dirty_sync = 1, prepared = 0, updated_at_ms = ? WHERE id = ?").useStmt { s ->
            s.bindLong(1, System.currentTimeMillis())
            s.bindText(2, sessionId)
            s.step()
        }
        Unit
    }

    /** Whether [sessionId] exists and has no completion time (deleted or not). */
    private fun isUnfinishedUnlocked(c: SQLiteConnection, sessionId: String): Boolean =
        c.prepare("SELECT completed_at IS NULL FROM workout_sessions WHERE id = ?").useStmt { s ->
            s.bindText(1, sessionId)
            s.step() && s.getLong(0) == 1L
        }

    /**
     * Completes a live workout. [keepLive]: it is the workout in progress being finished, which the
     * engine has already stopped calling active, so a pull may have deleted it in between; it is
     * brought back in this same transaction (the workout in progress is never deleted), unless another
     * finish completed it first. Without it, or so completed, a deleted workout is refused (null). [onCommitted] runs once it is completed, under the database
     * lock right after the commit (a sync pull's transaction runs wholly before or after it); it must
     * not suspend or block (the engine's state lock is fine: it comes after this one).
     */
    suspend fun markSessionCompleted(
        sessionId: String,
        keepLive: Boolean = false,
        heartRate: Pair<String, HeartRateSummary>? = null,
        onCommitted: () -> Unit = {}
    ): WorkoutSession? = withTx(afterCommit = { if (it != null) onCommitted() }) { c ->
        // Only while it is unfinished: once another finish (a phone's) completed it, it is no longer
        // in progress for a pull (LocalWorkoutEngine.completeSession), so a newer deletion a pull took
        // since stands. Brought back here, it would sync back over that deletion.
        if (keepLive && isUnfinishedUnlocked(c, sessionId)) HistoryEditSync.keepWorkoutLiveUnlocked(c, sessionId)
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)
        // A deleted workout isn't finished: it isn't stamped, and it's returned as missing (null), so
        // no completion event or hook runs for it. The engine still clears it if it was active.
        c.prepare(
            // The revision never moves back (see insertSetAndEvaluatePr).
            "UPDATE workout_sessions SET completed_at = COALESCE(completed_at, ?), updated_at_ms = MAX(?, updated_at_ms + 1), dirty_sync = 1, prepared = 0 " +
                "WHERE id = ? AND deleted_at_ms IS NULL"
        ).useStmt { s ->
            s.bindText(1, nowIso)
            s.bindLong(2, nowMs)
            s.bindText(3, sessionId)
            s.step()
        }
        val row = c.prepare(
            """
            SELECT ws.id, ws.user_id, ws.template_id, ws.started_at, ws.completed_at, $LIVE_SESSION_VOLUME_SQL, wt.name, ws.heart_rate_summary_json
            FROM workout_sessions ws
            LEFT JOIN workout_templates wt ON wt.id = ws.template_id
            WHERE ws.id = ? AND ws.deleted_at_ms IS NULL
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sessionId)
            if (s.step()) {
                val tplName = getNullableText(s, 6)
                val existingHr = getNullableText(s, 7)?.let {
                    runCatching { SwonalJson.decodeFromString<HeartRateSummary>(it) }.getOrNull()
                }
                WorkoutSession(
                    id = s.getText(0),
                    userId = s.getText(1),
                    templateId = getNullableText(s, 2),
                    startedAt = s.getText(3),
                    completedAt = getNullableText(s, 4),
                    totalVolume = s.getDouble(5),
                    template = tplName?.let { SessionTemplateSummary(it) },
                    setLogs = emptyList(),
                    heartRateSummary = existingHr
                )
            } else {
                null
            }
        } ?: return@withTx null
        var finalSummary = row.heartRateSummary
        if (finalSummary == null && heartRate != null && heartRate.first == row.userId) {
            val encoded = SwonalJson.encodeToString(heartRate.second)
            c.prepare(
                "UPDATE workout_sessions SET heart_rate_summary_json = ?, updated_at_ms = MAX(?, updated_at_ms), dirty_sync = 1 WHERE id = ?"
            ).useStmt { s ->
                s.bindText(1, encoded)
                s.bindLong(2, nowMs)
                s.bindText(3, sessionId)
                s.step()
            }
            finalSummary = heartRate.second
        }
        row.copy(setLogs = listSetLogsForSessionUnlocked(c, sessionId), heartRateSummary = finalSummary)
    }

    /**
     * The lifter's records, derived from their live sets (an edited or deleted set stops counting);
     * see [derivedPrsUnlocked]. The stored personal_records rows are for sync.
     */
    suspend fun listPrs(userId: String): List<PersonalRecord> = withDb { c -> derivedPrsUnlocked(c, userId) }

    /** One exercise's derived record, as in [listPrs] (overload hint, partner start weight). */
    suspend fun getPrForExercise(userId: String, exerciseId: String): PersonalRecord? = withDb { c ->
        derivedPrsUnlocked(c, userId, exerciseId).firstOrNull()
    }

    internal fun getPrForExerciseUnlocked(c: SQLiteConnection, userId: String, exerciseId: String): PersonalRecord? {
        return c.prepare(
            "SELECT id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at FROM personal_records WHERE user_id = ? AND exercise_id = ?"
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            if (s.step()) {
                PersonalRecord(
                    id = s.getText(0),
                    userId = s.getText(1),
                    exerciseId = s.getText(2),
                    oneRepMaxEst = s.getDouble(3),
                    maxWeightLb = s.getDouble(4),
                    updatedAt = s.getText(5)
                )
            } else {
                null
            }
        }
    }

    private fun readExercisePref(s: SQLiteStatement): ExercisePref = ExercisePref(
        userId = s.getText(0),
        exerciseId = s.getText(1),
        weightLb = s.getDouble(2),
        mode = s.getText(3),
        modifierPct = s.getLong(4).toInt(),
        accessory = s.getText(5),
        lastReps = if (s.isNull(6)) null else s.getLong(6).toInt(),
        lastTargetReps = if (s.isNull(7)) null else s.getLong(7).toInt(),
        updatedAt = s.getText(8),
        scope = s.getText(9)
    )

    private val exercisePrefColumns =
        "user_id, exercise_id, weight_lb, mode, modifier_pct, accessory, last_reps, last_target_reps, updated_at, scope"

    /** The lifter's remembered settings for an exercise in one [scope] (Free Lift, or a routine rep goal). */
    suspend fun getExercisePref(userId: String, exerciseId: String, scope: String): ExercisePref? = withDb { c ->
        c.prepare(
            "SELECT $exercisePrefColumns FROM exercise_settings WHERE user_id = ? AND exercise_id = ? AND scope = ?"
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            s.bindText(3, scope)
            if (s.step()) readExercisePref(s) else null
        }
    }

    /** Every remembered row, oldest save first (for the attachment memory every lifter's attachment resolves with). */
    suspend fun listExercisePrefs(): List<ExercisePref> = withDb { c ->
        c.prepare("SELECT $exercisePrefColumns FROM exercise_settings ORDER BY updated_at_ms ASC").useStmt { s ->
            val out = ArrayList<ExercisePref>()
            while (s.step()) out.add(readExercisePref(s))
            out
        }
    }

    /**
     * The lifter's most recent remembered settings for an exercise (e.g. its last attachment): in any scope,
     * or with [routineOnly] in a routine scope only (Free Lift memory never carries into a routine).
     */
    suspend fun getMostRecentExercisePref(
        userId: String,
        exerciseId: String,
        routineOnly: Boolean = false
    ): ExercisePref? = withDb { c ->
        // Routine rep-goal rows only, or any weight-bearing row (never the attachment-only memory)
        val scopeFilter = if (routineOnly) " AND scope LIKE 'routine:%'" else " AND scope <> ?"
        c.prepare(
            """
            SELECT $exercisePrefColumns FROM exercise_settings
            WHERE user_id = ? AND exercise_id = ?$scopeFilter ORDER BY updated_at_ms DESC LIMIT 1
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            if (!routineOnly) s.bindText(3, ExercisePref.SCOPE_ATTACHMENT)
            if (s.step()) readExercisePref(s) else null
        }
    }

    /**
     * The exercise this lifter most recently finished a Free Lift set on (still in the catalog), with those
     * settings. Routine memory never counts: launch reopens Free Lift, and routine memory never feeds it.
     */
    suspend fun getLatestExercisePref(userId: String): ExercisePref? = withDb { c ->
        c.prepare(
            """
            SELECT p.user_id, p.exercise_id, p.weight_lb, p.mode, p.modifier_pct, p.accessory, p.last_reps,
                   p.last_target_reps, p.updated_at, p.scope
            FROM exercise_settings p
            JOIN exercises e ON e.id = p.exercise_id AND e.deleted_at_ms IS NULL
            WHERE p.user_id = ? AND p.scope = ? ORDER BY p.updated_at_ms DESC LIMIT 1
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, ExercisePref.SCOPE_FREE_LIFT)
            if (s.step()) readExercisePref(s) else null
        }
    }

    suspend fun upsertExercisePref(pref: ExercisePref): ExercisePref = withTx { c ->
        val nowMs = System.currentTimeMillis()
        val nowIso = IsoTime.formatUtc(nowMs)
        c.prepare(
            """
            INSERT INTO exercise_settings(
                user_id, exercise_id, scope, weight_lb, mode, modifier_pct, accessory,
                last_reps, last_target_reps, updated_at, updated_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(user_id, exercise_id, scope) DO UPDATE SET
                weight_lb = excluded.weight_lb,
                mode = excluded.mode,
                modifier_pct = excluded.modifier_pct,
                accessory = excluded.accessory,
                last_reps = excluded.last_reps,
                last_target_reps = excluded.last_target_reps,
                updated_at = excluded.updated_at,
                updated_at_ms = excluded.updated_at_ms
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, pref.userId)
            s.bindText(2, pref.exerciseId)
            s.bindText(3, pref.scope)
            s.bindDouble(4, pref.weightLb)
            s.bindText(5, pref.mode)
            s.bindLong(6, pref.modifierPct.toLong())
            s.bindText(7, pref.accessory)
            if (pref.lastReps != null) s.bindLong(8, pref.lastReps.toLong()) else s.bindNull(8)
            if (pref.lastTargetReps != null) s.bindLong(9, pref.lastTargetReps.toLong()) else s.bindNull(9)
            s.bindText(10, nowIso)
            s.bindLong(11, nowMs)
            s.step()
        }
        pref.copy(updatedAt = nowIso)
    }

    suspend fun getRecentSetLogsForExercise(userId: String, exerciseId: String, limit: Int = 4): List<SetLog> = withDb { c ->
        val out = mutableListOf<SetLog>()
        c.prepare(
            """
            SELECT sl.id, sl.session_id, COALESCE(sl.user_id, ws.user_id), sl.exercise_id, sl.set_number, sl.mode, sl.modifier_pct,
                   sl.weight_lb, sl.reps_completed, sl.volume_lb, sl.rpe, sl.timestamp,
                   sl.target_reps, sl.target_weight_lb, sl.block_index, sl.step_index
            FROM set_logs sl
            JOIN workout_sessions ws ON ws.id = sl.session_id
            WHERE COALESCE(sl.user_id, ws.user_id) = ? AND sl.exercise_id = ?
              AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
            ORDER BY sl.timestamp DESC
            LIMIT ?
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            s.bindInt(3, limit)
            while (s.step()) {
                val ts = s.getText(11)
                val plan = readSetPlan(s, 12)
                out += SetLog(
                    id = s.getText(0),
                    sessionId = s.getText(1),
                    userId = s.getText(2),
                    exerciseId = s.getText(3),
                    setNumber = s.getInt(4),
                    mode = s.getText(5),
                    modifierPct = s.getInt(6),
                    weightLb = s.getDouble(7),
                    repsCompleted = s.getInt(8),
                    volumeLb = s.getDouble(9),
                    rpe = if (s.isNull(10)) null else s.getDouble(10),
                    targetReps = plan.targetReps,
                    targetWeightLb = plan.targetWeightLb,
                    blockIndex = plan.blockIndex,
                    stepIndex = plan.stepIndex,
                    timestamp = ts,
                    createdAt = ts
                )
            }
        }
        out
    }

    /** Creates an atomic SQLite snapshot backup via VACUUM INTO. */
    suspend fun exportBackupToFile(destFile: File): File = withDb { c ->
        destFile.parentFile?.mkdirs()
        if (destFile.exists()) destFile.delete()
        c.prepare("VACUUM INTO ?").useStmt { s ->
            s.bindText(1, destFile.absolutePath)
            s.step()
        }
        destFile
    }

    /**
     * Closes the connection between queries: waits under [dbMutex] for a [withDb] / [withTx]
     * block already running (closing the native handle under a statement being prepared on it
     * is a use-after-free in the bundled SQLite), then closes it for good; later blocks throw
     * [DatabaseClosedException]. Blocks the calling thread until it gets [dbMutex], with no
     * fixed deadline: the mutex is fair, so blocks already queued on it run before the close,
     * and busy_timeout bounds only a wait for SQLite's file lock, not how long a query runs.
     * Nothing in the app calls it today (only [com.swonal.kiosk.net.SwonalRepository.stop]
     * does, and nothing calls that); a main-thread caller would have to allow for that wait.
     *
     * Must not be called from inside a [withDb] / [withTx] block or from a coroutine holding
     * [dbMutex]: the mutex isn't reentrant, so that would deadlock. Calling it on a thread a
     * running block's caller resumes on is fine: the block releases the lock on Dispatchers.IO.
     */
    override fun close() {
        runBlocking {
            beforeCloseLockForTest?.invoke()
            dbMutex.withLock {
                closed = true
                runCatching { conn?.close() }
                conn = null
            }
        }
    }

    // --- Statement & Row Helpers ---

    internal fun queryLongUnlocked(c: SQLiteConnection, sql: String): Long =
        c.prepare(sql).useStmt { s -> if (s.step()) s.getLong(0) else 0L }

    internal fun bindNullableText(s: SQLiteStatement, idx: Int, value: String?) {
        if (value == null) s.bindNull(idx) else s.bindText(idx, value)
    }

    internal fun bindNullableLong(s: SQLiteStatement, idx: Int, value: Long?) {
        if (value == null) s.bindNull(idx) else s.bindLong(idx, value)
    }

    internal fun getNullableText(s: SQLiteStatement, idx: Int): String? =
        if (s.isNull(idx)) null else s.getText(idx)

    internal fun getNullableDouble(s: SQLiteStatement, idx: Int): Double? =
        if (s.isNull(idx)) null else s.getDouble(idx)

    internal fun getNullableLong(s: SQLiteStatement, idx: Int): Long? =
        if (s.isNull(idx)) null else s.getLong(idx)

    internal fun getNullableInt(s: SQLiteStatement, idx: Int): Int? =
        if (s.isNull(idx)) null else s.getInt(idx)

    /** Binds a [SetPlan] to 4 consecutive parameters: target_reps, target_weight_lb, block_index, step_index. */
    internal fun bindSetPlan(s: SQLiteStatement, firstIdx: Int, plan: SetPlan) {
        if (plan.targetReps != null) s.bindInt(firstIdx, plan.targetReps) else s.bindNull(firstIdx)
        if (plan.targetWeightLb != null) s.bindDouble(firstIdx + 1, plan.targetWeightLb) else s.bindNull(firstIdx + 1)
        if (plan.blockIndex != null) s.bindInt(firstIdx + 2, plan.blockIndex) else s.bindNull(firstIdx + 2)
        if (plan.stepIndex != null) s.bindInt(firstIdx + 3, plan.stepIndex) else s.bindNull(firstIdx + 3)
    }

    /** Reads a [SetPlan] from 4 consecutive columns in [bindSetPlan]'s order. */
    internal fun readSetPlan(s: SQLiteStatement, firstIdx: Int): SetPlan = SetPlan(
        targetReps = getNullableInt(s, firstIdx),
        targetWeightLb = getNullableDouble(s, firstIdx + 1),
        blockIndex = getNullableInt(s, firstIdx + 2),
        stepIndex = getNullableInt(s, firstIdx + 3)
    )

    /** Reads a stored comma list ("4,5"); '' / NULL = empty (recommended value only). */
    internal fun getAllowedList(s: SQLiteStatement, idx: Int, range: IntRange): List<Int> =
        if (s.isNull(idx)) emptyList() else ArmPositionSets.parseCsv(s.getText(idx), range)

    internal fun normalizeAllowedSets(ex: Exercise): Exercise = ex.copy(
        allowedHeights = ArmPositionSets.normalize(ex.allowedHeights, ex.recommendedHeight, ArmPositionSets.HEIGHT_RANGE),
        allowedRotations = ArmPositionSets.normalize(ex.allowedRotations, ex.recommendedRotation, ArmPositionSets.ROTATION_RANGE),
        allowedAngles = ArmPositionSets.normalize(ex.allowedAngles, ex.recommendedAngle, ArmPositionSets.ANGLE_RANGE)
    )

    /** Binds normalised allowed_heights, allowed_rotations, allowed_angles at idx, idx + 1, idx + 2. */
    internal fun bindAllowedSets(s: SQLiteStatement, idx: Int, ex: Exercise) {
        val n = normalizeAllowedSets(ex)
        s.bindText(idx, ArmPositionSets.toCsv(n.allowedHeights))
        s.bindText(idx + 1, ArmPositionSets.toCsv(n.allowedRotations))
        s.bindText(idx + 2, ArmPositionSets.toCsv(n.allowedAngles))
    }

    private fun readUserFromRow(s: SQLiteStatement): User = User(
        id = s.getText(0),
        name = s.getText(1),
        avatarColor = s.getText(2),
        preferredMusicProvider = s.getText(3),
        themeMode = s.getText(4),
        accentColor = s.getText(5),
        weightUnit = s.getText(6),
        createdAt = s.getText(7),
        updatedAt = userRevisionIso(s.getText(8), getNullableLong(s, 10)),
        weekStart = getNullableLong(s, 9)?.toInt()
    )

    /**
     * A profile's updatedAt as its revision: `updated_at_ms`, which sync, restore and the next save
     * compare, so a refresh picks the same copy the database would. Older writes could move only
     * `updated_at_ms` (e.g. the demo video setting), leaving `updated_at` behind; a missing or zero
     * `updated_at_ms` keeps the stored text.
     */
    private fun userRevisionIso(updatedAt: String, updatedAtMs: Long?): String =
        if (updatedAtMs == null || updatedAtMs <= 0L || IsoTime.parseUtcMs(updatedAt, -1L) == updatedAtMs) updatedAt
        else IsoTime.formatUtc(updatedAtMs)

    /** Reads the [EXERCISE_COLUMNS] projection starting at [offset]. */
    internal fun readExerciseFromRow(s: SQLiteStatement, offset: Int = 0): Exercise {
        val muscleGroup = getNullableText(s, offset + 2) ?: ""
        val unilateral = s.getInt(offset + 7) != 0
        val stored = readStoredExerciseFields(s, offset + 15)
        return Exercise(
            id = s.getText(offset),
            name = getNullableText(s, offset + 1) ?: "",
            muscleGroup = muscleGroup,
            accessory = getNullableText(s, offset + 3) ?: "HANDLES",
            recommendedHeight = s.getInt(offset + 4),
            recommendedRotation = s.getInt(offset + 5),
            recommendedAngle = s.getInt(offset + 6),
            unilateral = unilateral,
            notes = getNullableText(s, offset + 8),
            mediaUrl = getNullableText(s, offset + 9),
            allowedHeights = getAllowedList(s, offset + 10, ArmPositionSets.HEIGHT_RANGE),
            allowedRotations = getAllowedList(s, offset + 11, ArmPositionSets.ROTATION_RANGE),
            allowedAngles = getAllowedList(s, offset + 12, ArmPositionSets.ANGLE_RANGE),
            catalogKey = getNullableText(s, offset + 13),
            catalogRev = if (s.isNull(offset + 14)) null else s.getInt(offset + 14),
            muscleGroups = ExerciseFields.effectiveMuscleGroups(stored.muscleGroups, muscleGroup),
            place = stored.place ?: ExerciseFields.PLACE_TONAL,
            sides = stored.sides ?: ExerciseFields.defaultSides(unilateral),
            tracking = stored.tracking ?: ExerciseFields.TRACKING_REPS
        )
    }

    /**
     * The catalog part 3 columns as stored (muscle_groups, place, sides, tracking from [offset]):
     * null = no value yet (NULL, '[]' or an unknown value).
     */
    internal fun readStoredExerciseFields(s: SQLiteStatement, offset: Int): StoredExerciseFields = StoredExerciseFields(
        muscleGroups = ExerciseFields.decodeMuscleGroups(getNullableText(s, offset)).takeIf { it.isNotEmpty() },
        place = ExerciseFields.placeOrNull(getNullableText(s, offset + 1)),
        sides = ExerciseFields.sidesOrNull(getNullableText(s, offset + 2)),
        tracking = ExerciseFields.trackingOrNull(getNullableText(s, offset + 3))
    )

    internal companion object {
        /** The public exercise projection [readExerciseFromRow] reads (19 columns). */
        const val EXERCISE_COLUMNS =
            "id, name, muscle_group, accessory, recommended_height, recommended_rotation, recommended_angle, " +
                "unilateral, notes, media_url, allowed_heights, allowed_rotations, allowed_angles, " +
                "catalog_key, catalog_rev, muscle_groups, place, sides, tracking"
        /** Number of columns in [EXERCISE_COLUMNS]. */
        const val EXERCISE_COLUMN_COUNT = 19
        /** The workout_templates columns [readTemplateFromRow] reads, table aliased `wt`. */
        const val TEMPLATE_COLUMNS =
            "wt.id, wt.user_id, wt.name, wt.description, wt.blocks_json, wt.schedule_days_json, " +
                "wt.created_at, wt.updated_at, wt.archived_at_ms"
        /** The latest completed_at of a finished session that used the routine `wt` (null: never done). */
        private const val LAST_COMPLETED_COLUMN =
            "(SELECT MAX(ws.completed_at) FROM workout_sessions ws WHERE ws.template_id = wt.id AND ws.completed_at IS NOT NULL)"

        /** Number of columns in [TEMPLATE_COLUMNS]. */
        const val TEMPLATE_COLUMN_COUNT = 9
    }

    /**
     * Whether a routine uses the exercise. Reads the parsed JSON rather than decoded
     * [WorkoutBlock]s: decoding ignores unknown keys and defaults a missing `items` to
     * empty, which would hide a reference. Ids are compared decoded, so a JSON escape
     * (`\u0061` for `a`) can't hide one. A routine that isn't the shape
     * `[{ items: [{ exerciseId: "..." }] }]` counts as a use if any of its strings
     * mentions the id, and unparseable JSON if its raw text does (fail closed), like
     * server-app's blocksReferenceExercise.
     */
    private fun templateUsesExercise(t: WorkoutTemplate, exerciseId: String): Boolean {
        val root = runCatching { SwonalJson.parseToJsonElement(t.blocksJson) }.getOrNull()
            ?: return t.blocksJson.contains(exerciseId)
        fun mentions(e: JsonElement): Boolean = when (e) {
            is JsonPrimitive -> e.isString && e.content.contains(exerciseId)
            is JsonArray -> e.any(::mentions)
            is JsonObject -> e.any { (k, v) -> k.contains(exerciseId) || mentions(v) }
        }
        val blocks = root as? JsonArray ?: return mentions(root)
        for (block in blocks) {
            val items = (block as? JsonObject)?.get("items") as? JsonArray ?: return mentions(root)
            for (item in items) {
                val id = ((item as? JsonObject)?.get("exerciseId") as? JsonPrimitive)?.takeIf { it.isString }
                    ?: return mentions(root)
                if (id.content == exerciseId) return true
            }
        }
        return false
    }

    /** Reads [TEMPLATE_COLUMNS] (in that order) from the start of a row. */
    private fun readTemplateFromRow(s: SQLiteStatement): WorkoutTemplate {
        val blocksJson = s.getText(4)
        val scheduleJson = getNullableText(s, 5)
        val blocks = runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(blocksJson) }.getOrDefault(emptyList())
        val days = scheduleJson?.let {
            runCatching { SwonalJson.decodeFromString<List<Int>>(it) }.getOrDefault(emptyList())
                .filter { d -> d in 0..6 }
        }.orEmpty()
        return WorkoutTemplate(
            id = s.getText(0),
            userId = s.getText(1),
            name = s.getText(2),
            description = getNullableText(s, 3),
            blocksJson = blocksJson,
            blocks = blocks,
            scheduleDays = days,
            createdAt = s.getText(6),
            updatedAt = s.getText(7),
            archivedAt = getNullableLong(s, 8)?.let { IsoTime.formatUtc(it) }
        )
    }
}

internal inline fun <R> SQLiteStatement.useStmt(block: (SQLiteStatement) -> R): R {
    try {
        return block(this)
    } finally {
        runCatching { close() }
    }
}

/**
 * Thrown by [SwonalDatabase.withDb] / [SwonalDatabase.withTx] once the database is closed. A
 * [CancellationException], so a background job still running after its owner closed the database
 * (a repository stopped with work in flight) ends as cancelled rather than as an uncaught failure.
 */
class DatabaseClosedException : CancellationException("The local database is closed")
