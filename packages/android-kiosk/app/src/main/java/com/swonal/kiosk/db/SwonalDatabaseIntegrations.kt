package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.swonal.kiosk.db.history.HistoryEditSync
import com.swonal.kiosk.db.history.PrLog
import com.swonal.kiosk.db.history.PulledHistoryChanges
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.util.IsoTime
import kotlinx.serialization.encodeToString
import java.util.Calendar
import java.util.UUID

// --- Music Integrations ---

suspend fun SwonalDatabase.getMusicIntegration(userId: String, provider: String): StoredMusicIntegration? = withDb { c ->
    getMusicIntegrationUnlocked(c, userId, provider)
}

suspend fun SwonalDatabase.getAnyMusicIntegrationWithToken(provider: String): StoredMusicIntegration? = withDb { c ->
    c.prepare(
        """
        SELECT id, user_id, provider, access_token_enc, refresh_token_enc, token_expiry, preferred_device_id, metadata_json, created_at, updated_at
        FROM music_integrations
        WHERE provider = ? AND access_token_enc IS NOT NULL AND access_token_enc != ''
        ORDER BY updated_at_ms DESC LIMIT 1
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, provider)
        if (s.step()) readMusicIntegrationRow(s) else null
    }
}

private fun SwonalDatabase.getMusicIntegrationUnlocked(
    c: SQLiteConnection,
    userId: String,
    provider: String
): StoredMusicIntegration? {
    return c.prepare(
        """
        SELECT id, user_id, provider, access_token_enc, refresh_token_enc, token_expiry, preferred_device_id, metadata_json, created_at, updated_at
        FROM music_integrations WHERE user_id = ? AND provider = ?
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, provider)
        if (s.step()) readMusicIntegrationRow(s) else null
    }
}

private fun SwonalDatabase.readMusicIntegrationRow(s: androidx.sqlite.SQLiteStatement): StoredMusicIntegration {
    val accessEnc = getNullableText(s, 3)
    val refreshEnc = getNullableText(s, 4)
    return StoredMusicIntegration(
        id = s.getText(0),
        userId = s.getText(1),
        provider = s.getText(2),
        accessToken = accessEnc?.let { cipher.decrypt(it) },
        refreshToken = refreshEnc?.let { cipher.decrypt(it) },
        tokenExpiry = if (s.isNull(5)) null else s.getInt(5),
        preferredDeviceId = getNullableText(s, 6),
        metadataJson = getNullableText(s, 7),
        createdAt = s.getText(8),
        updatedAt = s.getText(9)
    )
}

suspend fun SwonalDatabase.upsertMusicIntegration(
    userId: String,
    provider: String,
    accessToken: String? = null,
    refreshToken: String? = null,
    tokenExpiry: Int? = null,
    preferredDeviceId: String? = null,
    metadataJson: String? = null,
    preserveExistingTokensWhenNull: Boolean = true
): StoredMusicIntegration = withTx { c ->
    val existing = getMusicIntegrationUnlocked(c, userId, provider)
    val nowMs = System.currentTimeMillis()
    val nowIso = IsoTime.formatUtc(nowMs)
    val id = existing?.id ?: UUID.randomUUID().toString()
    val createdAt = existing?.createdAt ?: nowIso

    val finalAccess = accessToken ?: if (preserveExistingTokensWhenNull) existing?.accessToken else null
    val finalRefresh = refreshToken ?: if (preserveExistingTokensWhenNull) existing?.refreshToken else null
    val finalExpiry = tokenExpiry ?: if (preserveExistingTokensWhenNull) existing?.tokenExpiry else null
    val finalDevice = preferredDeviceId ?: existing?.preferredDeviceId
    val finalMeta = metadataJson ?: existing?.metadataJson

    val accessEnc = finalAccess?.takeIf { it.isNotBlank() }?.let { cipher.encrypt(it) }
    val refreshEnc = finalRefresh?.takeIf { it.isNotBlank() }?.let { cipher.encrypt(it) }

    c.prepare(
        """
        INSERT INTO music_integrations(
            id, user_id, provider, access_token_enc, refresh_token_enc, token_expiry,
            preferred_device_id, metadata_json, created_at, updated_at, updated_at_ms
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(user_id, provider) DO UPDATE SET
            access_token_enc = excluded.access_token_enc,
            refresh_token_enc = excluded.refresh_token_enc,
            token_expiry = excluded.token_expiry,
            preferred_device_id = excluded.preferred_device_id,
            metadata_json = excluded.metadata_json,
            updated_at = excluded.updated_at,
            updated_at_ms = excluded.updated_at_ms
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, id)
        s.bindText(2, userId)
        s.bindText(3, provider)
        bindNullableText(s, 4, accessEnc)
        bindNullableText(s, 5, refreshEnc)
        if (finalExpiry != null) s.bindInt(6, finalExpiry) else s.bindNull(6)
        bindNullableText(s, 7, finalDevice)
        bindNullableText(s, 8, finalMeta)
        s.bindText(9, createdAt)
        s.bindText(10, nowIso)
        s.bindLong(11, nowMs)
        s.step()
    }
    StoredMusicIntegration(
        id, userId, provider, finalAccess, finalRefresh, finalExpiry, finalDevice, finalMeta, createdAt, nowIso
    )
}

// --- Nostr Swocial Credentials, Friends & Feed Cache ---

suspend fun SwonalDatabase.getNostrCredentials(userId: String): StoredNostrCredentials? = withDb { c ->
    c.prepare(
        """
        SELECT id, name, nostr_priv_key_enc, nostr_pub_key_hex, nostr_npub, nostr_relays_json, share_workouts
        FROM users WHERE id = ? AND deleted_at_ms IS NULL
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        if (!s.step()) return@useStmt null
        val privEnc = getNullableText(s, 2)
        val relaysRaw = getNullableText(s, 5)
        val relays = relaysRaw?.let {
            runCatching { SwonalJson.decodeFromString<List<String>>(it) }.getOrNull()
        }?.takeIf { it.isNotEmpty() } ?: emptyList()
        StoredNostrCredentials(
            userId = s.getText(0),
            userName = s.getText(1),
            privKeyHex = privEnc?.let { cipher.decrypt(it) },
            pubKeyHex = getNullableText(s, 3),
            npub = getNullableText(s, 4),
            relays = relays,
            shareWorkouts = s.getInt(6) != 0
        )
    }
}

suspend fun SwonalDatabase.saveNostrIdentity(
    userId: String,
    privKeyHex: String?,
    pubKeyHex: String?,
    npub: String?,
    relays: List<String>,
    shareWorkouts: Boolean? = null
) = withTx { c ->
    val nowMs = nextUserRevisionUnlocked(c, userId)
    val nowIso = IsoTime.formatUtc(nowMs)
    val privEnc = privKeyHex?.takeIf { it.isNotBlank() }?.let { cipher.encrypt(it) }
    val relaysJson = SwonalJson.encodeToString(relays)
    c.prepare(
        """
        UPDATE users SET
            nostr_priv_key_enc = COALESCE(?, nostr_priv_key_enc),
            nostr_pub_key_hex = COALESCE(?, nostr_pub_key_hex),
            nostr_npub = COALESCE(?, nostr_npub),
            nostr_relays_json = ?,
            share_workouts = COALESCE(?, share_workouts),
            updated_at = ?,
            updated_at_ms = ?,
            dirty_sync = 1
        WHERE id = ?
        """.trimIndent()
    ).useStmt { s ->
        bindNullableText(s, 1, privEnc)
        bindNullableText(s, 2, pubKeyHex)
        bindNullableText(s, 3, npub)
        s.bindText(4, relaysJson)
        if (shareWorkouts != null) s.bindInt(5, if (shareWorkouts) 1 else 0) else s.bindNull(5)
        s.bindText(6, nowIso)
        s.bindLong(7, nowMs)
        s.bindText(8, userId)
        s.step()
    }
}

suspend fun SwonalDatabase.listFriends(userId: String): List<StoredFriendRecord> = withDb { c ->
    val out = mutableListOf<StoredFriendRecord>()
    c.prepare(
        """
        SELECT id, user_id, npub, pubkey_hex, display_name, avatar_url, relays_json, last_seen_at, created_at, updated_at, updated_at_ms, deleted_at_ms
        FROM friends WHERE user_id = ? AND deleted_at_ms IS NULL ORDER BY display_name ASC
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        while (s.step()) {
            out += StoredFriendRecord(
                id = s.getText(0),
                userId = s.getText(1),
                npub = s.getText(2),
                pubkeyHex = s.getText(3),
                displayName = s.getText(4),
                avatarUrl = getNullableText(s, 5),
                relaysJson = getNullableText(s, 6),
                lastSeenAt = getNullableText(s, 7),
                createdAt = s.getText(8),
                updatedAt = s.getText(9),
                updatedAtMs = s.getLong(10),
                deletedAtMs = getNullableLong(s, 11)
            )
        }
    }
    out
}

suspend fun SwonalDatabase.upsertFriend(
    userId: String,
    npub: String,
    pubkeyHex: String,
    displayName: String,
    relaysJson: String
): StoredFriendRecord = withTx { c ->
    val nowMs = System.currentTimeMillis()
    val nowIso = IsoTime.formatUtc(nowMs)
    val id = c.prepare("SELECT id, created_at FROM friends WHERE user_id = ? AND pubkey_hex = ?").useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, pubkeyHex)
        if (s.step()) s.getText(0) to s.getText(1) else (UUID.randomUUID().toString() to nowIso)
    }
    c.prepare(
        """
        INSERT INTO friends(
            id, user_id, npub, pubkey_hex, display_name, relays_json, created_at, updated_at, updated_at_ms, deleted_at_ms, dirty_sync
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 1)
        ON CONFLICT(user_id, pubkey_hex) DO UPDATE SET
            npub = excluded.npub,
            display_name = excluded.display_name,
            relays_json = excluded.relays_json,
            updated_at = excluded.updated_at,
            updated_at_ms = excluded.updated_at_ms,
            deleted_at_ms = NULL,
            dirty_sync = 1
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, id.first)
        s.bindText(2, userId)
        s.bindText(3, npub)
        s.bindText(4, pubkeyHex)
        s.bindText(5, displayName)
        s.bindText(6, relaysJson)
        s.bindText(7, id.second)
        s.bindText(8, nowIso)
        s.bindLong(9, nowMs)
        s.step()
    }
    StoredFriendRecord(id.first, userId, npub, pubkeyHex, displayName, null, relaysJson, null, id.second, nowIso, nowMs, null)
}

suspend fun SwonalDatabase.deleteFriend(userId: String, friendId: String): Boolean = withTx { c ->
    val nowMs = System.currentTimeMillis()
    c.prepare("UPDATE friends SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE user_id = ? AND id = ?")
        .useStmt { s ->
            s.bindLong(1, nowMs)
            s.bindLong(2, nowMs)
            s.bindText(3, userId)
            s.bindText(4, friendId)
            s.step()
        }
    true
}

suspend fun SwonalDatabase.upsertFriendActivity(
    friendPubkeyHex: String,
    friendDisplayName: String?,
    eventId: String,
    kind: Int,
    createdAtIso: String,
    contentJson: String
) = withTx { c ->
    val nowIso = IsoTime.nowIso()
    val id = UUID.randomUUID().toString()
    c.prepare(
        """
        INSERT INTO friend_activities(id, friend_pubkey_hex, friend_display_name, event_id, kind, created_at, content_json, received_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(event_id) DO UPDATE SET
            friend_display_name = COALESCE(excluded.friend_display_name, friend_activities.friend_display_name),
            content_json = excluded.content_json
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, id)
        s.bindText(2, friendPubkeyHex)
        bindNullableText(s, 3, friendDisplayName)
        s.bindText(4, eventId)
        s.bindInt(5, kind)
        s.bindText(6, createdAtIso)
        s.bindText(7, contentJson)
        s.bindText(8, nowIso)
        s.step()
    }
}

suspend fun SwonalDatabase.listFriendActivities(pubkeys: List<String>, limit: Int = 50): List<StoredFriendActivityRecord> = withDb { c ->
    if (pubkeys.isEmpty()) return@withDb emptyList()
    val placeholders = pubkeys.joinToString(",") { "?" }
    val sql = """
        SELECT id, friend_pubkey_hex, friend_display_name, event_id, kind, created_at, content_json, received_at
        FROM friend_activities
        WHERE friend_pubkey_hex IN ($placeholders)
        ORDER BY created_at DESC LIMIT ?
    """.trimIndent()
    val out = mutableListOf<StoredFriendActivityRecord>()
    c.prepare(sql).useStmt { s ->
        pubkeys.forEachIndexed { idx, pk -> s.bindText(idx + 1, pk) }
        s.bindInt(pubkeys.size + 1, limit.coerceIn(1, 200))
        while (s.step()) {
            out += StoredFriendActivityRecord(
                id = s.getText(0),
                friendPubkeyHex = s.getText(1),
                friendDisplayName = getNullableText(s, 2),
                eventId = s.getText(3),
                kind = s.getInt(4),
                createdAt = s.getText(5),
                contentJson = s.getText(6),
                receivedAt = s.getText(7)
            )
        }
    }
    out
}

suspend fun SwonalDatabase.getFriendActivityByEventId(eventId: String): StoredFriendActivityRecord? = withDb { c ->
    c.prepare(
        "SELECT id, friend_pubkey_hex, friend_display_name, event_id, kind, created_at, content_json, received_at FROM friend_activities WHERE event_id = ?"
    ).useStmt { s ->
        s.bindText(1, eventId)
        if (s.step()) {
            StoredFriendActivityRecord(
                id = s.getText(0),
                friendPubkeyHex = s.getText(1),
                friendDisplayName = getNullableText(s, 2),
                eventId = s.getText(3),
                kind = s.getInt(4),
                createdAt = s.getText(5),
                contentJson = s.getText(6),
                receivedAt = s.getText(7)
            )
        } else null
    }
}

suspend fun SwonalDatabase.updateFriendLastSeen(userId: String, pubkeyHex: String, iso: String) = withTx { c ->
    c.prepare("UPDATE friends SET last_seen_at = ? WHERE user_id = ? AND pubkey_hex = ?").useStmt { s ->
        s.bindText(1, iso)
        s.bindText(2, userId)
        s.bindText(3, pubkeyHex)
        s.step()
    }
}

// --- Sync Outbox Collection, Merge & Restore ---

/**
 * set_logs columns for a [StoredSetLogSyncRecord], in [readSetLogSyncRecord]'s order. An inferred
 * lifter (the session owner filled in for a set that had none) goes out as NULL, so a fallback is
 * never passed on as a recorded lifter.
 */
private const val SET_LOG_SYNC_COLUMNS =
    "id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, rpe, " +
        "timestamp, updated_at_ms, target_reps, target_weight_lb, block_index, step_index, " +
        "CASE WHEN user_id_inferred = 1 THEN NULL ELSE user_id END, deleted_at_ms"

private fun SwonalDatabase.readSetLogSyncRecord(s: SQLiteStatement): StoredSetLogSyncRecord {
    val plan = readSetPlan(s, 12)
    return StoredSetLogSyncRecord(
        id = s.getText(0), sessionId = s.getText(1), exerciseId = s.getText(2), setNumber = s.getInt(3),
        mode = s.getText(4), modifierPct = s.getInt(5), weightLb = s.getDouble(6), repsCompleted = s.getInt(7),
        volumeLb = s.getDouble(8), rpe = getNullableDouble(s, 9), timestamp = s.getText(10), updatedAtMs = s.getLong(11),
        targetReps = plan.targetReps, targetWeightLb = plan.targetWeightLb,
        blockIndex = plan.blockIndex, stepIndex = plan.stepIndex,
        userId = getNullableText(s, 16), deletedAtMs = getNullableLong(s, 17), revisionMs = s.getLong(11)
    )
}

suspend fun SwonalDatabase.countDirtySyncRows(): Int = withDb { c ->
    val tables = listOf("users", "exercises", "workout_templates", "workout_sessions", "set_logs", "personal_records", "friends")
    var total = 0L
    for (t in tables) {
        total += queryLongUnlocked(c, "SELECT COUNT(*) FROM $t WHERE dirty_sync = 1")
    }
    total.toInt()
}

suspend fun SwonalDatabase.collectSyncPushRequest(deviceId: String = "tonal-kiosk"): SyncPushRequest = withDb { c ->
    fun readUsers(where: String): List<StoredUserSyncRecord> = c.prepare(
        "SELECT id, name, avatar_color, preferred_music_provider, theme_mode, accent_color, weight_unit, nostr_pub_key_hex, nostr_npub, nostr_relays_json, share_workouts, demo_pip_enabled, created_at, updated_at, updated_at_ms, deleted_at_ms, week_start FROM users WHERE $where"
    ).useStmt { s ->
        val out = mutableListOf<StoredUserSyncRecord>()
        while (s.step()) {
            out += StoredUserSyncRecord(
                id = s.getText(0), name = s.getText(1), avatarColor = s.getText(2),
                preferredMusicProvider = s.getText(3), themeMode = s.getText(4), accentColor = s.getText(5),
                weightUnit = s.getText(6), nostrPubKeyHex = getNullableText(s, 7), nostrNpub = getNullableText(s, 8),
                nostrRelays = getNullableText(s, 9), shareWorkouts = s.getInt(10) != 0,
                demoPipEnabled = s.getInt(11) != 0, createdAt = s.getText(12), updatedAt = s.getText(13),
                updatedAtMs = s.getLong(14), deletedAtMs = getNullableLong(s, 15),
                // Only a valid day is pushed (the server rejects the whole push otherwise); an invalid
                // stored value is sent as missing, which keeps the server's value.
                weekStart = getNullableLong(s, 16)?.takeIf { it in Calendar.SUNDAY..Calendar.SATURDAY }?.toInt()
            )
        }
        out
    }
    val users = readUsers("dirty_sync = 1")
    // The unchanged profile of every lifter a pushed set records: the server stores a lifter only if
    // it has that profile (it may never have had it, e.g. after a restore). Sent apart from users, so
    // the server only creates a missing profile from it and never merges it over one it has.
    val lifterProfiles = readUsers(
        "dirty_sync = 0 AND id IN (SELECT user_id FROM set_logs WHERE dirty_sync = 1 AND user_id_inferred = 0 AND user_id IS NOT NULL)"
    )

    val exercises = mutableListOf<StoredExerciseSyncRecord>()
    c.prepare(
        "SELECT id, name, muscle_group, accessory, recommended_height, recommended_rotation, recommended_angle, unilateral, notes, media_url, updated_at_ms, deleted_at_ms, allowed_heights, allowed_rotations, allowed_angles, catalog_key, catalog_rev, catalog_hash, muscle_groups, place, sides, tracking FROM exercises WHERE dirty_sync = 1"
    ).useStmt { s ->
        while (s.step()) {
            exercises += StoredExerciseSyncRecord(
                id = s.getText(0), name = s.getText(1), muscleGroup = s.getText(2),
                accessory = s.getText(3), recommendedHeight = s.getInt(4), recommendedRotation = s.getInt(5),
                recommendedAngle = s.getInt(6), unilateral = s.getInt(7) != 0,
                notes = getNullableText(s, 8), mediaUrl = getNullableText(s, 9),
                updatedAtMs = s.getLong(10), deletedAtMs = getNullableLong(s, 11),
                allowedHeights = getAllowedList(s, 12, ArmPositionSets.HEIGHT_RANGE),
                allowedRotations = getAllowedList(s, 13, ArmPositionSets.ROTATION_RANGE),
                allowedAngles = getAllowedList(s, 14, ArmPositionSets.ANGLE_RANGE),
                catalogKey = getNullableText(s, 15),
                catalogRev = getNullableLong(s, 16)?.toInt(),
                catalogHash = getNullableText(s, 17)
            ).withStoredFields(readStoredExerciseFields(s, 18))
        }
    }

    val templates = mutableListOf<StoredTemplateSyncRecord>()
    c.prepare(
        "SELECT id, user_id, name, description, blocks_json, schedule_days_json, created_at, updated_at, updated_at_ms, deleted_at_ms, archived_at_ms FROM workout_templates WHERE dirty_sync = 1"
    ).useStmt { s ->
        while (s.step()) {
            val days = getNullableText(s, 5)?.let {
                runCatching { SwonalJson.decodeFromString<List<Int>>(it) }.getOrDefault(emptyList())
            }.orEmpty()
            templates += StoredTemplateSyncRecord(
                id = s.getText(0), userId = s.getText(1), name = s.getText(2),
                description = getNullableText(s, 3), blocksJson = s.getText(4), scheduleDays = days,
                createdAt = s.getText(6), updatedAt = s.getText(7),
                updatedAtMs = s.getLong(8), deletedAtMs = getNullableLong(s, 9),
                archivedAtMs = getNullableLong(s, 10)
            )
        }
    }

    val sessions = mutableListOf<StoredSessionSyncRecord>()
    c.prepare(
        "SELECT id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms, deleted_at_ms, heart_rate_summary_json FROM workout_sessions WHERE dirty_sync = 1"
    ).useStmt { s ->
        while (s.step()) {
            sessions += StoredSessionSyncRecord(
                id = s.getText(0), userId = s.getText(1), templateId = getNullableText(s, 2),
                startedAt = s.getText(3), completedAt = getNullableText(s, 4),
                totalVolume = s.getDouble(5), updatedAtMs = s.getLong(6),
                deletedAtMs = getNullableLong(s, 7), revisionMs = s.getLong(6),
                heartRateSummaryJson = getNullableText(s, 8)
            )
        }
    }

    val setLogs = mutableListOf<StoredSetLogSyncRecord>()
    c.prepare(
        "SELECT $SET_LOG_SYNC_COLUMNS FROM set_logs WHERE dirty_sync = 1"
    ).useStmt { s ->
        while (s.step()) {
            setLogs += readSetLogSyncRecord(s)
        }
    }

    val prs = mutableListOf<StoredPrSyncRecord>()
    c.prepare(
        "SELECT id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms FROM personal_records WHERE dirty_sync = 1"
    ).useStmt { s ->
        while (s.step()) {
            prs += StoredPrSyncRecord(
                id = s.getText(0), userId = s.getText(1), exerciseId = s.getText(2),
                oneRepMaxEst = s.getDouble(3), maxWeightLb = s.getDouble(4),
                updatedAt = s.getText(5), updatedAtMs = s.getLong(6)
            )
        }
    }

    val friends = mutableListOf<StoredFriendRecord>()
    c.prepare(
        "SELECT id, user_id, npub, pubkey_hex, display_name, avatar_url, relays_json, last_seen_at, created_at, updated_at, updated_at_ms, deleted_at_ms FROM friends WHERE dirty_sync = 1"
    ).useStmt { s ->
        while (s.step()) {
            friends += StoredFriendRecord(
                id = s.getText(0), userId = s.getText(1), npub = s.getText(2), pubkeyHex = s.getText(3),
                displayName = s.getText(4), avatarUrl = getNullableText(s, 5), relaysJson = getNullableText(s, 6),
                lastSeenAt = getNullableText(s, 7), createdAt = s.getText(8), updatedAt = s.getText(9),
                updatedAtMs = s.getLong(10), deletedAtMs = getNullableLong(s, 11)
            )
        }
    }

    SyncPushRequest(
        deviceId = deviceId,
        pushedAtMs = System.currentTimeMillis(),
        users = users,
        exercises = exercises,
        templates = templates,
        sessions = sessions,
        setLogs = setLogs,
        personalRecords = prs,
        friends = friends,
        lifterProfiles = lifterProfiles
    )
}

suspend fun SwonalDatabase.markPushedClean(
    pushed: SyncPushRequest,
    exerciseIdRemap: Map<String, String> = emptyMap()
) = withTx { c ->
    // Remap any local exercise UUIDs that matched a pre-existing canonical server Exercise by name
    for ((oldId, newId) in exerciseIdRemap) {
        if (oldId != newId) {
            remapExerciseIdUnlocked(c, oldId, newId)
        }
    }
    fun clearDirty(table: String, ids: List<String>, updatedMsById: Map<String, Long>, exactRevision: Boolean = false) {
        val comparison = if (exactRevision) "=" else "<="
        for (id in ids) {
            val ts = updatedMsById[id] ?: Long.MAX_VALUE
            c.prepare("UPDATE $table SET dirty_sync = 0 WHERE id = ? AND updated_at_ms $comparison ?").useStmt { s ->
                s.bindText(1, id)
                s.bindLong(2, ts)
                s.step()
            }
        }
    }
    clearDirty("users", pushed.users.map { it.id }, pushed.users.associate { it.id to it.updatedAtMs })
    clearDirty("exercises", pushed.exercises.map { exerciseIdRemap[it.id] ?: it.id }, pushed.exercises.associate { (exerciseIdRemap[it.id] ?: it.id) to it.updatedAtMs })
    // Routine edits advance their revision even within one clock tick or after a clock rollback.
    // Acknowledging the sent revision must never clear a concurrent edit, archive, or deletion.
    clearDirty("workout_templates", pushed.templates.map { it.id }, pushed.templates.associate { it.id to it.updatedAtMs }, exactRevision = true)
    clearDirty("workout_sessions", pushed.sessions.map { it.id }, pushed.sessions.associate { it.id to it.updatedAtMs })
    clearDirty("set_logs", pushed.setLogs.map { it.id }, pushed.setLogs.associate { it.id to it.updatedAtMs })
    clearDirty("personal_records", pushed.personalRecords.map { it.id }, pushed.personalRecords.associate { it.id to it.updatedAtMs })
    clearDirty("friends", pushed.friends.map { it.id }, pushed.friends.associate { it.id to it.updatedAtMs })
}

private fun SwonalDatabase.remapExerciseIdUnlocked(c: SQLiteConnection, oldId: String, newId: String) {
    val existingOld = c.prepare("SELECT name, muscle_group, accessory, recommended_height, recommended_rotation, recommended_angle, unilateral, notes, media_url, updated_at_ms, allowed_heights, allowed_rotations, allowed_angles, deleted_at_ms FROM exercises WHERE id = ?").useStmt { s ->
        s.bindText(1, oldId)
        if (s.step()) {
            StoredExerciseSyncRecord(
                id = oldId, name = s.getText(0), muscleGroup = s.getText(1), accessory = s.getText(2),
                recommendedHeight = s.getInt(3), recommendedRotation = s.getInt(4), recommendedAngle = s.getInt(5),
                unilateral = s.getInt(6) != 0, notes = getNullableText(s, 7), mediaUrl = getNullableText(s, 8),
                updatedAtMs = s.getLong(9),
                allowedHeights = getAllowedList(s, 10, ArmPositionSets.HEIGHT_RANGE),
                allowedRotations = getAllowedList(s, 11, ArmPositionSets.ROTATION_RANGE),
                allowedAngles = getAllowedList(s, 12, ArmPositionSets.ANGLE_RANGE),
                deletedAtMs = getNullableLong(s, 13)
            )
        } else null
    } ?: return

    // Update blocks inside templates
    val templatesToFix = mutableListOf<Pair<String, String>>()
    c.prepare("SELECT id, blocks_json FROM workout_templates WHERE blocks_json LIKE ?").useStmt { s ->
        s.bindText(1, "%$oldId%")
        while (s.step()) {
            templatesToFix += s.getText(0) to s.getText(1)
        }
    }
    for ((tplId, blocksJson) in templatesToFix) {
        val replaced = blocksJson.replace(oldId, newId)
        c.prepare("UPDATE workout_templates SET blocks_json = ? WHERE id = ?").useStmt { s ->
            s.bindText(1, replaced)
            s.bindText(2, tplId)
            s.step()
        }
    }

    // Temporarily rename old row to avoid UNIQUE(name) conflict when inserting canonical server ID
    c.prepare("UPDATE exercises SET name = ? WHERE id = ?").useStmt { s ->
        s.bindText(1, "${existingOld.name}__legacy_$oldId")
        s.bindText(2, oldId)
        s.step()
    }
    // The newer fields follow the newer row (the canonical one on a tie) as a sync write onto the other would:
    // an unset field never replaces a known one in either direction (unset = not known, as in a pull), and the
    // newer row's muscleGroup / unilateral move the other row's stored list and sides along. Worked out here;
    // the merge below writes them.
    fun storedFieldsOf(id: String): Triple<Long, Pair<String, Boolean>, StoredExerciseFields>? =
        c.prepare("SELECT updated_at_ms, muscle_group, unilateral, muscle_groups, place, sides, tracking FROM exercises WHERE id = ?").useStmt { s ->
            s.bindText(1, id)
            if (s.step()) Triple(s.getLong(0), s.getText(1) to (s.getInt(2) != 0), readStoredExerciseFields(s, 3)) else null
        }
    val oldFields = storedFieldsOf(oldId)
    val mergedFields = storedFieldsOf(newId)?.let { canonicalFields ->
        if (oldFields == null) return@let canonicalFields.third
        val (winner, loser) = if (oldFields.first > canonicalFields.first) oldFields to canonicalFields else canonicalFields to oldFields
        val (_, winnerLegacy, w) = winner
        val l = loser.third
        val groups = ExerciseFields.resolveMuscleGroupsWrite(winnerLegacy.first, w.muscleGroups, l.muscleGroups)
        val sides = ExerciseFields.resolveSidesWrite(w.sides, winnerLegacy.second, l.sides)
        StoredExerciseFields(
            muscleGroups = groups.muscleGroups ?: l.muscleGroups,
            place = w.place ?: l.place,
            sides = sides.sides ?: l.sides,
            tracking = w.tracking ?: l.tracking
        )
    }
    // The canonical row may already be here (the insert below is then ignored): merge the old row into it,
    // last writer wins on updated_at_ms, so a newer local edit or deletion isn't lost, and the result stays
    // dirty if either row was. No-op when the canonical row is absent.
    c.prepare(
        """
        UPDATE exercises SET
            name = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN ? ELSE exercises.name END,
            muscle_group = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.muscle_group ELSE exercises.muscle_group END,
            accessory = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.accessory ELSE exercises.accessory END,
            recommended_height = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.recommended_height ELSE exercises.recommended_height END,
            recommended_rotation = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.recommended_rotation ELSE exercises.recommended_rotation END,
            recommended_angle = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.recommended_angle ELSE exercises.recommended_angle END,
            unilateral = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.unilateral ELSE exercises.unilateral END,
            notes = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.notes ELSE exercises.notes END,
            media_url = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.media_url ELSE exercises.media_url END,
            allowed_heights = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.allowed_heights ELSE exercises.allowed_heights END,
            allowed_rotations = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.allowed_rotations ELSE exercises.allowed_rotations END,
            allowed_angles = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.allowed_angles ELSE exercises.allowed_angles END,
            deleted_at_ms = CASE WHEN o.updated_at_ms > exercises.updated_at_ms THEN o.deleted_at_ms ELSE exercises.deleted_at_ms END,
            muscle_groups = ?, place = ?, sides = ?, tracking = ?,
            updated_at_ms = MAX(o.updated_at_ms, exercises.updated_at_ms),
            dirty_sync = MAX(o.dirty_sync, exercises.dirty_sync)
        FROM exercises AS o
        WHERE exercises.id = ? AND o.id = ?
        """.trimIndent()
    ).useStmt { s ->
        // The old row's name was set aside above; the canonical row takes the real one if the old row wins.
        s.bindText(1, existingOld.name)
        bindNullableText(s, 2, mergedFields?.muscleGroups?.let { ExerciseFields.encodeMuscleGroups(it) })
        bindNullableText(s, 3, mergedFields?.place)
        bindNullableText(s, 4, mergedFields?.sides)
        bindNullableText(s, 5, mergedFields?.tracking)
        s.bindText(6, newId)
        s.bindText(7, oldId)
        s.step()
    }
    c.prepare(
        """
        INSERT OR IGNORE INTO exercises(
            id, name, muscle_group, accessory, recommended_height, recommended_rotation, recommended_angle,
            unilateral, notes, media_url, updated_at_ms,
            allowed_heights, allowed_rotations, allowed_angles, deleted_at_ms, dirty_sync,
            muscle_groups, place, sides, tracking
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, (SELECT dirty_sync FROM exercises WHERE id = ?),
            (SELECT muscle_groups FROM exercises WHERE id = ?), (SELECT place FROM exercises WHERE id = ?),
            (SELECT sides FROM exercises WHERE id = ?), (SELECT tracking FROM exercises WHERE id = ?))
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, newId)
        s.bindText(2, existingOld.name)
        s.bindText(3, existingOld.muscleGroup)
        s.bindText(4, existingOld.accessory)
        s.bindInt(5, existingOld.recommendedHeight)
        s.bindInt(6, existingOld.recommendedRotation)
        s.bindInt(7, existingOld.recommendedAngle)
        s.bindInt(8, if (existingOld.unilateral) 1 else 0)
        bindNullableText(s, 9, existingOld.notes)
        bindNullableText(s, 10, existingOld.mediaUrl)
        s.bindLong(11, existingOld.updatedAtMs)
        bindAllowedSets(s, 12, existingOld.toPublicExercise())
        // A deleted local row stays deleted under the canonical id; the pull's LWW decides from there.
        bindNullableLong(s, 15, existingOld.deletedAtMs)
        // So does a dirty one stay dirty: the pull's LWW sees a local edit, and an edit made after the
        // push was collected is still pushed (markPushedClean only clears rows up to the pushed stamp).
        s.bindText(16, oldId)
        // The catalog part 3 columns as stored (unset stays unset).
        for (i in 17..20) s.bindText(i, oldId)
        s.step()
    }
    // The canonical row keeps the local catalog bookkeeping (the pull then fills or keeps it).
    c.prepare(
        """
        UPDATE exercises SET
            catalog_key = (SELECT catalog_key FROM exercises WHERE id = ?),
            catalog_rev = (SELECT catalog_rev FROM exercises WHERE id = ?),
            catalog_hash = (SELECT catalog_hash FROM exercises WHERE id = ?)
        WHERE id = ? AND catalog_key IS NULL
        """.trimIndent()
    ).useStmt { s ->
        for (i in 1..3) s.bindText(i, oldId)
        s.bindText(4, newId)
        s.step()
    }
    c.prepare("UPDATE set_logs SET exercise_id = ? WHERE exercise_id = ?").useStmt { s ->
        s.bindText(1, newId)
        s.bindText(2, oldId)
        s.step()
    }
    // Preserve maximum PR records when merging oldId -> newId for overlapping (user_id, exercise_id) pairs
    c.prepare(
        """
        UPDATE personal_records SET
            one_rep_max_est = MAX(
                one_rep_max_est,
                COALESCE((SELECT p2.one_rep_max_est FROM personal_records p2 WHERE p2.user_id = personal_records.user_id AND p2.exercise_id = ?), 0.0)
            ),
            max_weight_lb = MAX(
                max_weight_lb,
                COALESCE((SELECT p2.max_weight_lb FROM personal_records p2 WHERE p2.user_id = personal_records.user_id AND p2.exercise_id = ?), 0.0)
            )
        WHERE exercise_id = ? AND user_id IN (SELECT user_id FROM personal_records WHERE exercise_id = ?)
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, oldId)
        s.bindText(2, oldId)
        s.bindText(3, newId)
        s.bindText(4, oldId)
        s.step()
    }
    c.prepare("DELETE FROM personal_records WHERE exercise_id = ? AND user_id IN (SELECT user_id FROM personal_records WHERE exercise_id = ?)").useStmt { s ->
        s.bindText(1, oldId)
        s.bindText(2, newId)
        s.step()
    }
    c.prepare("UPDATE personal_records SET exercise_id = ? WHERE exercise_id = ?").useStmt { s ->
        s.bindText(1, newId)
        s.bindText(2, oldId)
        s.step()
    }
    // Move remembered per-lifter settings to the canonical ID (keeping the newer row per lifter and scope on
    // collision) before the old exercise is deleted, which would otherwise cascade-delete them.
    c.prepare(
        """
        DELETE FROM exercise_settings WHERE exercise_id = ? AND EXISTS (
            SELECT 1 FROM exercise_settings o
            WHERE o.exercise_id = ? AND o.user_id = exercise_settings.user_id AND o.scope = exercise_settings.scope
              AND o.updated_at_ms > exercise_settings.updated_at_ms
        )
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, newId)
        s.bindText(2, oldId)
        s.step()
    }
    c.prepare(
        """
        DELETE FROM exercise_settings WHERE exercise_id = ? AND EXISTS (
            SELECT 1 FROM exercise_settings n
            WHERE n.exercise_id = ? AND n.user_id = exercise_settings.user_id AND n.scope = exercise_settings.scope
        )
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, oldId)
        s.bindText(2, newId)
        s.step()
    }
    c.prepare("UPDATE exercise_settings SET exercise_id = ? WHERE exercise_id = ?").useStmt { s ->
        s.bindText(1, newId)
        s.bindText(2, oldId)
        s.step()
    }
    c.prepare("DELETE FROM exercises WHERE id = ?").useStmt { s ->
        s.bindText(1, oldId)
        s.step()
    }
    // The merged sets now replay as one exercise.
    c.prepare("DELETE FROM pr_events WHERE exercise_id = ?").useStmt { s ->
        s.bindText(1, oldId)
        s.step()
    }
    PrLog.rebuildUnlocked(c, exerciseId = newId)
}

/** The record with the catalog part 3 columns as stored (null = no value yet). */
private fun StoredExerciseSyncRecord.withStoredFields(f: StoredExerciseFields) =
    copy(muscleGroups = f.muscleGroups, place = f.place, sides = f.sides, tracking = f.tracking)

/** A managedHash: 64 lowercase hex digits. */
private val HASH_PATTERN = Regex("^[0-9a-f]{64}$")

/**
 * Merges [pull] into the local tables, then rebuilds the PR log for the (lifter, exercise) pairs
 * of the pulled sets, or all of it when [rebuildWholePrLog] (a restore).
 */
suspend fun SwonalDatabase.applyPulledSync(
    pull: SyncPullResponse,
    preferRemoteOnInitialImport: Boolean = false,
    rebuildWholePrLog: Boolean = false,
    /** A normal sync pull cannot replace a routine still waiting for push acknowledgement. */
    preserveDirtyTemplates: Boolean = false,
    /**
     * The workouts in progress (read inside the transaction): the active one and any being finished.
     * A pull never edits or deletes them.
     */
    inProgress: () -> Set<String> = { emptySet() }
) = withTx { c ->
    val inProgressIds = inProgress()
    val historyChanges = PulledHistoryChanges()
    val exWins = if (preferRemoteOnInitialImport) "(exercises.dirty_sync = 0 OR excluded.updated_at_ms >= exercises.updated_at_ms)" else "excluded.updated_at_ms >= exercises.updated_at_ms"
    val userWins = if (preferRemoteOnInitialImport) "(users.dirty_sync = 0 OR excluded.updated_at_ms >= users.updated_at_ms)" else "excluded.updated_at_ms >= users.updated_at_ms"
    val templateVersionWins = if (preferRemoteOnInitialImport) "(workout_templates.dirty_sync = 0 OR excluded.updated_at_ms >= workout_templates.updated_at_ms)" else "excluded.updated_at_ms >= workout_templates.updated_at_ms"
    // Check dirty state inside this transaction: a UI edit can happen after the push returned.
    val tplWins = if (preserveDirtyTemplates) "(workout_templates.dirty_sync = 0 AND ($templateVersionWins))" else templateVersionWins

    // On initial server import, clear untouched demo PRs and templates (dirty_sync = 0) so placeholder
    // seed data never inflates real PRs or leaves ghost demo templates alongside real server data.
    if (preferRemoteOnInitialImport && pull.users.isNotEmpty()) {
        c.prepare("DELETE FROM personal_records WHERE dirty_sync = 0").useStmt { it.step() }
        c.prepare(
            "DELETE FROM workout_templates WHERE dirty_sync = 0 AND id NOT IN (SELECT DISTINCT template_id FROM workout_sessions WHERE template_id IS NOT NULL)"
        ).useStmt { it.step() }
    }

    // 1. Exercises (match by name, then by catalog key, so server canonical UUIDs win cleanly)
    for (ex in pull.exercises) {
        val hasId = c.prepare("SELECT 1 FROM exercises WHERE id = ?").useStmt { s ->
            s.bindText(1, ex.id)
            s.step()
        }
        val existingIdByName = c.prepare("SELECT id FROM exercises WHERE name = ?").useStmt { s ->
            s.bindText(1, ex.name)
            if (s.step()) s.getText(0) else null
        }
        // The same built-in held here under another id and name (e.g. renamed on one side): merge by key.
        val existingIdByKey = if (!hasId && existingIdByName == null && !ex.catalogKey.isNullOrBlank()) {
            c.prepare(
                "SELECT id FROM exercises WHERE catalog_key = ? ORDER BY deleted_at_ms IS NOT NULL, updated_at_ms DESC LIMIT 1"
            ).useStmt { s ->
                s.bindText(1, ex.catalogKey!!)
                if (s.step()) s.getText(0) else null
            }
        } else null
        val localId = existingIdByName ?: existingIdByKey
        if (localId != null && localId != ex.id) {
            remapExerciseIdUnlocked(c, localId, ex.id)
        }
        // Catalog part 3 fields: absent, null or invalid keeps the stored value (a new row stays unset).
        // muscle_group stays muscle_groups[0] and unilateral stays sides != together, as on server-app.
        val storedFields = c.prepare("SELECT muscle_groups, sides FROM exercises WHERE id = ?").useStmt { s ->
            s.bindText(1, ex.id)
            if (s.step()) {
                ExerciseFields.decodeMuscleGroups(getNullableText(s, 0)).takeIf { it.isNotEmpty() } to
                    ExerciseFields.sidesOrNull(getNullableText(s, 1))
            } else null
        }
        val groupsWrite = ExerciseFields.resolveMuscleGroupsWrite(ex.muscleGroup, ex.muscleGroups, storedFields?.first)
        val sidesWrite = ExerciseFields.resolveSidesWrite(ex.sides, ex.unilateral, storedFields?.second)
        c.prepare(
            """
            INSERT INTO exercises(
                id, name, muscle_group, accessory, recommended_height, recommended_rotation, recommended_angle,
                unilateral, notes, media_url, updated_at_ms, deleted_at_ms, dirty_sync,
                allowed_heights, allowed_rotations, allowed_angles,
                catalog_key, catalog_rev, catalog_hash,
                muscle_groups, place, sides, tracking
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                name = CASE WHEN $exWins THEN excluded.name ELSE exercises.name END,
                muscle_group = CASE WHEN $exWins THEN excluded.muscle_group ELSE exercises.muscle_group END,
                accessory = CASE WHEN $exWins THEN excluded.accessory ELSE exercises.accessory END,
                recommended_height = CASE WHEN $exWins THEN excluded.recommended_height ELSE exercises.recommended_height END,
                recommended_rotation = CASE WHEN $exWins THEN excluded.recommended_rotation ELSE exercises.recommended_rotation END,
                recommended_angle = CASE WHEN $exWins THEN excluded.recommended_angle ELSE exercises.recommended_angle END,
                unilateral = CASE WHEN $exWins THEN excluded.unilateral ELSE exercises.unilateral END,
                notes = CASE WHEN $exWins THEN excluded.notes ELSE exercises.notes END,
                media_url = CASE WHEN $exWins THEN excluded.media_url ELSE exercises.media_url END,
                allowed_heights = CASE WHEN $exWins AND ? = 1 THEN excluded.allowed_heights ELSE exercises.allowed_heights END,
                allowed_rotations = CASE WHEN $exWins AND ? = 1 THEN excluded.allowed_rotations ELSE exercises.allowed_rotations END,
                allowed_angles = CASE WHEN $exWins AND ? = 1 THEN excluded.allowed_angles ELSE exercises.allowed_angles END,
                deleted_at_ms = CASE WHEN $exWins THEN excluded.deleted_at_ms ELSE exercises.deleted_at_ms END,
                muscle_groups = CASE WHEN $exWins AND excluded.muscle_groups IS NOT NULL THEN excluded.muscle_groups ELSE exercises.muscle_groups END,
                place = CASE WHEN $exWins AND excluded.place IS NOT NULL THEN excluded.place ELSE exercises.place END,
                sides = CASE WHEN $exWins AND excluded.sides IS NOT NULL THEN excluded.sides ELSE exercises.sides END,
                tracking = CASE WHEN $exWins AND excluded.tracking IS NOT NULL THEN excluded.tracking ELSE exercises.tracking END,
                -- Catalog bookkeeping: key fill-only; rev and hash ride a winning write of the same key.
                catalog_key = COALESCE(exercises.catalog_key, excluded.catalog_key),
                catalog_rev = CASE WHEN $exWins AND excluded.catalog_rev IS NOT NULL
                    AND (exercises.catalog_key IS NULL OR exercises.catalog_key = excluded.catalog_key)
                    THEN excluded.catalog_rev ELSE exercises.catalog_rev END,
                catalog_hash = CASE WHEN $exWins AND excluded.catalog_hash IS NOT NULL
                    AND (exercises.catalog_key IS NULL OR exercises.catalog_key = excluded.catalog_key)
                    THEN excluded.catalog_hash ELSE exercises.catalog_hash END,
                updated_at_ms = CASE WHEN $exWins THEN excluded.updated_at_ms ELSE exercises.updated_at_ms END,
                dirty_sync = CASE WHEN $exWins THEN 0 ELSE exercises.dirty_sync END
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, ex.id)
            s.bindText(2, ex.name)
            s.bindText(3, groupsWrite.muscleGroup ?: ex.muscleGroup)
            s.bindText(4, ex.accessory)
            s.bindInt(5, ex.recommendedHeight)
            s.bindInt(6, ex.recommendedRotation)
            s.bindInt(7, ex.recommendedAngle)
            s.bindInt(8, if (sidesWrite.unilateral ?: ex.unilateral) 1 else 0)
            bindNullableText(s, 9, ex.notes)
            bindNullableText(s, 10, ex.mediaUrl)
            s.bindLong(11, ex.updatedAtMs)
            bindNullableLong(s, 12, ex.deletedAtMs)
            // Missing allowed* -> '' for brand-new rows; existing rows keep local sets (flags 23-25).
            bindAllowedSets(s, 13, ex.toPublicExercise())
            bindNullableText(s, 16, ex.catalogKey?.takeIf { it.isNotBlank() })
            if (ex.catalogRev != null && ex.catalogRev >= 1) s.bindInt(17, ex.catalogRev) else s.bindNull(17)
            bindNullableText(s, 18, ex.catalogHash?.takeIf { HASH_PATTERN.matches(it) })
            bindNullableText(s, 19, groupsWrite.muscleGroups?.let { ExerciseFields.encodeMuscleGroups(it) })
            bindNullableText(s, 20, ExerciseFields.placeOrNull(ex.place))
            bindNullableText(s, 21, sidesWrite.sides)
            bindNullableText(s, 22, ExerciseFields.trackingOrNull(ex.tracking))
            s.bindInt(23, if (ex.allowedHeights != null) 1 else 0)
            s.bindInt(24, if (ex.allowedRotations != null) 1 else 0)
            s.bindInt(25, if (ex.allowedAngles != null) 1 else 0)
            s.step()
        }
    }

    // 2. Users (LWW by updatedAtMs; untouched local seeds yield to server on initial import)
    for (u in pull.users) {
        c.prepare(
            """
            INSERT INTO users(
                id, name, avatar_color, preferred_music_provider, theme_mode, accent_color, weight_unit,
                nostr_pub_key_hex, nostr_npub, nostr_relays_json, share_workouts, demo_pip_enabled,
                created_at, updated_at, updated_at_ms, deleted_at_ms, dirty_sync, week_start
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
            ON CONFLICT(id) DO UPDATE SET
                name = CASE WHEN $userWins THEN excluded.name ELSE users.name END,
                avatar_color = CASE WHEN $userWins THEN excluded.avatar_color ELSE users.avatar_color END,
                preferred_music_provider = CASE WHEN $userWins THEN excluded.preferred_music_provider ELSE users.preferred_music_provider END,
                theme_mode = CASE WHEN $userWins THEN excluded.theme_mode ELSE users.theme_mode END,
                accent_color = CASE WHEN $userWins THEN excluded.accent_color ELSE users.accent_color END,
                weight_unit = CASE WHEN $userWins THEN excluded.weight_unit ELSE users.weight_unit END,
                week_start = CASE WHEN $userWins THEN COALESCE(excluded.week_start, users.week_start) ELSE users.week_start END,
                nostr_pub_key_hex = CASE WHEN $userWins AND excluded.nostr_pub_key_hex IS NOT NULL THEN excluded.nostr_pub_key_hex ELSE users.nostr_pub_key_hex END,
                nostr_npub = CASE WHEN $userWins AND excluded.nostr_npub IS NOT NULL THEN excluded.nostr_npub ELSE users.nostr_npub END,
                nostr_relays_json = CASE WHEN $userWins AND excluded.nostr_relays_json IS NOT NULL THEN excluded.nostr_relays_json ELSE users.nostr_relays_json END,
                share_workouts = CASE WHEN $userWins THEN excluded.share_workouts ELSE users.share_workouts END,
                demo_pip_enabled = CASE WHEN $userWins THEN excluded.demo_pip_enabled ELSE users.demo_pip_enabled END,
                updated_at = CASE WHEN $userWins THEN excluded.updated_at ELSE users.updated_at END,
                deleted_at_ms = CASE WHEN $userWins THEN excluded.deleted_at_ms ELSE users.deleted_at_ms END,
                updated_at_ms = CASE WHEN $userWins THEN excluded.updated_at_ms ELSE users.updated_at_ms END,
                dirty_sync = CASE WHEN $userWins THEN 0 ELSE users.dirty_sync END
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, u.id); s.bindText(2, u.name); s.bindText(3, u.avatarColor)
            s.bindText(4, u.preferredMusicProvider); s.bindText(5, u.themeMode); s.bindText(6, u.accentColor)
            s.bindText(7, u.weightUnit); bindNullableText(s, 8, u.nostrPubKeyHex)
            bindNullableText(s, 9, u.nostrNpub); bindNullableText(s, 10, u.nostrRelays)
            s.bindInt(11, if (u.shareWorkouts) 1 else 0); s.bindInt(12, if (u.demoPipEnabled) 1 else 0)
            s.bindText(13, u.createdAt.ifBlank { IsoTime.nowIso() })
            s.bindText(14, u.updatedAt.ifBlank { IsoTime.nowIso() })
            s.bindLong(15, u.updatedAtMs); bindNullableLong(s, 16, u.deletedAtMs)
            // A value outside 1..7 (e.g. from an edited JSON backup) is dropped, so the local value is
            // kept: stored, it would later make the server reject the whole sync push.
            bindNullableLong(s, 17, u.weekStart?.takeIf { it in Calendar.SUNDAY..Calendar.SATURDAY }?.toLong())
            s.step()
        }
    }

    // Prune untouched ghost demo users (dirty_sync = 0, no local sessions/sets/templates/friends;
    // a work-in partner may own sets only inside someone else's session)
    // that are not present on the server during initial import.
    if (preferRemoteOnInitialImport && pull.users.isNotEmpty()) {
        val remoteIds = pull.users.map { it.id }.toSet()
        val localCleanIds = mutableListOf<String>()
        c.prepare(
            """
            SELECT u.id FROM users u
            WHERE u.dirty_sync = 0
              AND NOT EXISTS (SELECT 1 FROM workout_sessions ws WHERE ws.user_id = u.id)
              AND NOT EXISTS (SELECT 1 FROM set_logs sl WHERE sl.user_id = u.id)
              AND NOT EXISTS (SELECT 1 FROM workout_templates wt WHERE wt.user_id = u.id)
              AND NOT EXISTS (SELECT 1 FROM friends f WHERE f.user_id = u.id)
            """.trimIndent()
        ).useStmt { s ->
            while (s.step()) localCleanIds += s.getText(0)
        }
        for (id in localCleanIds) {
            if (id !in remoteIds) {
                c.prepare("DELETE FROM users WHERE id = ? AND dirty_sync = 0").useStmt { s ->
                    s.bindText(1, id)
                    s.step()
                }
            }
        }
    }

    // 3. Templates (LWW by updatedAtMs). archived_at_ms follows the winner too, unless the sender
    // predates archiving (field absent = ARCHIVED_UNKNOWN, ?12 = 0): then the local value stays.
    for (t in pull.templates) {
        val daysJson = SwonalJson.encodeToString(t.scheduleDays.filter { it in 0..6 }.distinct().sorted())
        val archivedKnown = t.archivedAtMs == null || t.archivedAtMs >= 0
        c.prepare(
            """
            INSERT INTO workout_templates(
                id, user_id, name, description, blocks_json, schedule_days_json, created_at, updated_at, updated_at_ms, deleted_at_ms, dirty_sync, archived_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
            ON CONFLICT(id) DO UPDATE SET
                archived_at_ms = CASE WHEN $tplWins AND ?12 = 1 THEN excluded.archived_at_ms ELSE workout_templates.archived_at_ms END,
                name = CASE WHEN $tplWins THEN excluded.name ELSE workout_templates.name END,
                description = CASE WHEN $tplWins THEN excluded.description ELSE workout_templates.description END,
                blocks_json = CASE WHEN $tplWins THEN excluded.blocks_json ELSE workout_templates.blocks_json END,
                schedule_days_json = CASE WHEN $tplWins THEN excluded.schedule_days_json ELSE workout_templates.schedule_days_json END,
                updated_at = CASE WHEN $tplWins THEN excluded.updated_at ELSE workout_templates.updated_at END,
                deleted_at_ms = CASE WHEN $tplWins THEN excluded.deleted_at_ms ELSE workout_templates.deleted_at_ms END,
                updated_at_ms = CASE WHEN $tplWins THEN excluded.updated_at_ms ELSE workout_templates.updated_at_ms END,
                dirty_sync = CASE WHEN $tplWins THEN 0 ELSE workout_templates.dirty_sync END
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, t.id); s.bindText(2, t.userId); s.bindText(3, t.name)
            bindNullableText(s, 4, t.description); s.bindText(5, t.blocksJson); s.bindText(6, daysJson)
            s.bindText(7, t.createdAt.ifBlank { IsoTime.nowIso() })
            s.bindText(8, t.updatedAt.ifBlank { IsoTime.nowIso() })
            s.bindLong(9, t.updatedAtMs); bindNullableLong(s, 10, t.deletedAtMs)
            bindNullableLong(s, 11, t.archivedAtMs?.takeIf { archivedKnown })
            s.bindInt(12, if (archivedKnown) 1 else 0)
            s.step()
        }
    }

    // 4. Sessions & SetLogs (union; edits and deletion marks from an edit-aware server apply
    // update-if-newer, see db/history/HistoryEditSync.kt; total_volume = the live sets). A set's lifter
    // never changes once recorded. A row with no lifter, or with one inferred from its session's owner
    // (user_id_inferred = 1: back-filled, or pulled without one), takes the next pulled lifter for the
    // same set (same session; a set id under another session is left alone). Push and
    // export send NULL for an inferred lifter, so a fallback never travels as a recorded one.
    for (sess in pull.sessions) {
        val before = if (sess.revisionMs != null) HistoryEditSync.sessionStateUnlocked(c, sess.id) else null
        c.prepare(
            """
            INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms, dirty_sync, deleted_at_ms, heart_rate_summary_json)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                completed_at = COALESCE(workout_sessions.completed_at, excluded.completed_at),
                total_volume = MAX(workout_sessions.total_volume, excluded.total_volume),
                updated_at_ms = MAX(workout_sessions.updated_at_ms, excluded.updated_at_ms),
                heart_rate_summary_json = COALESCE(workout_sessions.heart_rate_summary_json, excluded.heart_rate_summary_json)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sess.id); s.bindText(2, sess.userId); bindNullableText(s, 3, sess.templateId)
            s.bindText(4, sess.startedAt); bindNullableText(s, 5, sess.completedAt)
            s.bindDouble(6, sess.totalVolume); s.bindLong(7, HistoryEditSync.storedRevision(sess.revisionMs, sess.updatedAtMs))
            bindNullableLong(s, 8, if (sess.revisionMs != null && !sess.deletedAtMs.isOmittedMark()) sess.deletedAtMs else null)
            bindNullableText(s, 9, sess.heartRateSummaryJson)
            s.step()
        }
        HistoryEditSync.applyPulledSessionMarkUnlocked(c, sess, before, inProgressIds, historyChanges)
        historyChanges.sessions += sess.id
    }

    // The PR log changes only for a set that is new here or whose (lifter, exercise) the pull
    // changes; a set already stored as it is changes nothing, so a repeated pull replays nothing.
    fun storedPrPairs(): Map<String, Pair<String?, String>> = c.prepare(
        "SELECT user_id, exercise_id FROM set_logs WHERE id = ?"
    ).useStmt { s ->
        val out = HashMap<String, Pair<String?, String>>()
        for (sl in pull.setLogs) {
            s.bindText(1, sl.id)
            if (s.step()) out[sl.id] = (if (s.isNull(0)) null else s.getText(0)) to s.getText(1)
            s.reset()
        }
        out
    }
    val prPairsBefore = if (rebuildWholePrLog) emptyMap() else storedPrPairs()
    // A lifter must name a profile this kiosk has (deleted ones count; the pull's users are merged
    // above, and the server sends the profile of every lifter its sets name). "" or an id with no
    // profile is stored as no lifter, i.e. the inferred session owner, never as a recorded lifter.
    val knownLifters = mutableMapOf<String, Boolean>()
    fun knownLifter(id: String?): String? {
        if (id.isNullOrBlank()) return null
        val known = knownLifters.getOrPut(id) {
            c.prepare("SELECT 1 FROM users WHERE id = ?").useStmt { q -> q.bindText(1, id); q.step() }
        }
        return id.takeIf { known }
    }
    for (sl in pull.setLogs) {
        val lifter = knownLifter(sl.userId)
        c.prepare(
            """
            INSERT INTO set_logs(
                id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb,
                reps_completed, volume_lb, rpe, timestamp, updated_at_ms, dirty_sync, user_id, user_id_inferred,
                deleted_at_ms, target_reps, target_weight_lb, block_index, step_index
            ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, 0,
                COALESCE(?13, (SELECT user_id FROM workout_sessions WHERE id = ?2)), ?13 IS NULL,
                ?14, ?15, ?16, ?17, ?18)
            ON CONFLICT(id) DO UPDATE SET
                user_id = CASE WHEN ?13 IS NOT NULL AND set_logs.session_id = ?2
                        AND (set_logs.user_id IS NULL OR set_logs.user_id_inferred = 1)
                    THEN ?13 ELSE set_logs.user_id END,
                user_id_inferred = CASE WHEN ?13 IS NOT NULL AND set_logs.session_id = ?2
                        AND (set_logs.user_id IS NULL OR set_logs.user_id_inferred = 1)
                    THEN 0 ELSE set_logs.user_id_inferred END
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sl.id); s.bindText(2, sl.sessionId); s.bindText(3, sl.exerciseId)
            s.bindInt(4, sl.setNumber); s.bindText(5, sl.mode); s.bindInt(6, sl.modifierPct)
            s.bindDouble(7, sl.weightLb); s.bindInt(8, sl.repsCompleted); s.bindDouble(9, sl.volumeLb)
            if (sl.rpe != null) s.bindDouble(10, sl.rpe) else s.bindNull(10)
            s.bindText(11, sl.timestamp); s.bindLong(12, HistoryEditSync.storedRevision(sl.revisionMs, sl.updatedAtMs))
            bindNullableText(s, 13, lifter)
            bindNullableLong(s, 14, if (sl.revisionMs != null && !sl.deletedAtMs.isOmittedMark()) sl.deletedAtMs else null)
            bindSetPlan(s, 15, SetPlan(sl.targetReps, sl.targetWeightLb, sl.blockIndex, sl.stepIndex).sanitized())
            s.step()
        }
        HistoryEditSync.applyPulledSetEditUnlocked(c, sl, inProgressIds, historyChanges)
        historyChanges.sessions += sl.sessionId
    }
    if (rebuildWholePrLog) {
        PrLog.rebuildUnlocked(c)
    } else {
        val prPairs = LinkedHashSet(historyChanges.prPairs)
        for ((id, after) in storedPrPairs()) {
            val before = prPairsBefore[id]
            if (before == after) continue
            for ((userId, exerciseId) in listOfNotNull(before, after)) {
                if (userId != null) prPairs += userId to exerciseId
            }
        }
        for ((userId, exerciseId) in prPairs) PrLog.rebuildUnlocked(c, userId, exerciseId)
    }
    HistoryEditSync.recomputeVolumesUnlocked(c, historyChanges.sessions)

    // 5. PersonalRecords (max-envelope merge). A PR with no estimated 1RM came from a set with no
    // completed reps: skip it so it can't create a PR or raise an existing PR's max weight.
    for (pr in pull.personalRecords) {
        if (!(pr.oneRepMaxEst > 0.0)) continue
        c.prepare(
            """
            INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms, dirty_sync)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0)
            ON CONFLICT(user_id, exercise_id) DO UPDATE SET
                one_rep_max_est = MAX(personal_records.one_rep_max_est, excluded.one_rep_max_est),
                max_weight_lb = MAX(personal_records.max_weight_lb, excluded.max_weight_lb),
                updated_at = CASE WHEN excluded.updated_at_ms >= personal_records.updated_at_ms THEN excluded.updated_at ELSE personal_records.updated_at END,
                updated_at_ms = MAX(personal_records.updated_at_ms, excluded.updated_at_ms)
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, pr.id); s.bindText(2, pr.userId); s.bindText(3, pr.exerciseId)
            s.bindDouble(4, pr.oneRepMaxEst); s.bindDouble(5, pr.maxWeightLb)
            s.bindText(6, pr.updatedAt.ifBlank { IsoTime.nowIso() }); s.bindLong(7, pr.updatedAtMs)
            s.step()
        }
    }

    // 6. Friends
    for (f in pull.friends) {
        c.prepare(
            """
            INSERT INTO friends(
                id, user_id, npub, pubkey_hex, display_name, avatar_url, relays_json, last_seen_at,
                created_at, updated_at, updated_at_ms, deleted_at_ms, dirty_sync
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
            ON CONFLICT(user_id, pubkey_hex) DO UPDATE SET
                npub = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms THEN excluded.npub ELSE friends.npub END,
                display_name = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms THEN excluded.display_name ELSE friends.display_name END,
                avatar_url = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms THEN excluded.avatar_url ELSE friends.avatar_url END,
                relays_json = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms THEN excluded.relays_json ELSE friends.relays_json END,
                last_seen_at = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms AND excluded.last_seen_at IS NOT NULL THEN excluded.last_seen_at ELSE friends.last_seen_at END,
                deleted_at_ms = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms THEN excluded.deleted_at_ms ELSE friends.deleted_at_ms END,
                updated_at = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms THEN excluded.updated_at ELSE friends.updated_at END,
                updated_at_ms = MAX(friends.updated_at_ms, excluded.updated_at_ms),
                dirty_sync = CASE WHEN excluded.updated_at_ms >= friends.updated_at_ms THEN 0 ELSE friends.dirty_sync END
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, f.id); s.bindText(2, f.userId); s.bindText(3, f.npub); s.bindText(4, f.pubkeyHex)
            s.bindText(5, f.displayName); bindNullableText(s, 6, f.avatarUrl); bindNullableText(s, 7, f.relaysJson)
            bindNullableText(s, 8, f.lastSeenAt); s.bindText(9, f.createdAt.ifBlank { IsoTime.nowIso() })
            s.bindText(10, f.updatedAt.ifBlank { IsoTime.nowIso() })
            s.bindLong(11, f.updatedAtMs); bindNullableLong(s, 12, f.deletedAtMs)
            s.step()
        }
    }
}

suspend fun SwonalDatabase.exportRestoreBundle(): RestoreBundleDto = withDb { c ->
    // Collect all rows including tombstones so FK parents (users/exercises/templates) never dangle on restore
    val users = mutableListOf<StoredUserSyncRecord>()
    c.prepare("SELECT id, name, avatar_color, preferred_music_provider, theme_mode, accent_color, weight_unit, nostr_pub_key_hex, nostr_npub, nostr_relays_json, share_workouts, demo_pip_enabled, created_at, updated_at, updated_at_ms, deleted_at_ms, week_start FROM users").useStmt { s ->
        while (s.step()) {
            users += StoredUserSyncRecord(
                id = s.getText(0), name = s.getText(1), avatarColor = s.getText(2),
                preferredMusicProvider = s.getText(3), themeMode = s.getText(4), accentColor = s.getText(5),
                weightUnit = s.getText(6), nostrPubKeyHex = getNullableText(s, 7), nostrNpub = getNullableText(s, 8),
                nostrRelays = getNullableText(s, 9), shareWorkouts = s.getInt(10) != 0,
                demoPipEnabled = s.getInt(11) != 0, createdAt = s.getText(12), updatedAt = s.getText(13),
                updatedAtMs = s.getLong(14), deletedAtMs = getNullableLong(s, 15),
                weekStart = getNullableLong(s, 16)?.toInt()
            )
        }
    }
    val exercises = mutableListOf<StoredExerciseSyncRecord>()
    c.prepare("SELECT id, name, muscle_group, accessory, recommended_height, recommended_rotation, recommended_angle, unilateral, notes, media_url, updated_at_ms, deleted_at_ms, allowed_heights, allowed_rotations, allowed_angles, catalog_key, catalog_rev, catalog_hash, muscle_groups, place, sides, tracking FROM exercises").useStmt { s ->
        while (s.step()) {
            exercises += StoredExerciseSyncRecord(
                id = s.getText(0), name = s.getText(1), muscleGroup = s.getText(2), accessory = s.getText(3),
                recommendedHeight = s.getInt(4), recommendedRotation = s.getInt(5), recommendedAngle = s.getInt(6),
                unilateral = s.getInt(7) != 0, notes = getNullableText(s, 8), mediaUrl = getNullableText(s, 9),
                updatedAtMs = s.getLong(10), deletedAtMs = getNullableLong(s, 11),
                allowedHeights = getAllowedList(s, 12, ArmPositionSets.HEIGHT_RANGE),
                allowedRotations = getAllowedList(s, 13, ArmPositionSets.ROTATION_RANGE),
                allowedAngles = getAllowedList(s, 14, ArmPositionSets.ANGLE_RANGE),
                catalogKey = getNullableText(s, 15),
                catalogRev = getNullableLong(s, 16)?.toInt(),
                catalogHash = getNullableText(s, 17)
            ).withStoredFields(readStoredExerciseFields(s, 18))
        }
    }
    val templates = mutableListOf<StoredTemplateSyncRecord>()
    c.prepare("SELECT id, user_id, name, description, blocks_json, schedule_days_json, created_at, updated_at, updated_at_ms, deleted_at_ms, archived_at_ms FROM workout_templates").useStmt { s ->
        while (s.step()) {
            val days = getNullableText(s, 5)?.let { runCatching { SwonalJson.decodeFromString<List<Int>>(it) }.getOrDefault(emptyList()) }.orEmpty()
            templates += StoredTemplateSyncRecord(
                id = s.getText(0), userId = s.getText(1), name = s.getText(2), description = getNullableText(s, 3),
                blocksJson = s.getText(4), scheduleDays = days, createdAt = s.getText(6), updatedAt = s.getText(7),
                updatedAtMs = s.getLong(8), deletedAtMs = getNullableLong(s, 9), archivedAtMs = getNullableLong(s, 10)
            )
        }
    }
    val sessions = mutableListOf<StoredSessionSyncRecord>()
    c.prepare("SELECT id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms, deleted_at_ms, heart_rate_summary_json FROM workout_sessions WHERE prepared = 0").useStmt { s ->
        while (s.step()) {
            sessions += StoredSessionSyncRecord(
                id = s.getText(0), userId = s.getText(1), templateId = getNullableText(s, 2),
                startedAt = s.getText(3), completedAt = getNullableText(s, 4), totalVolume = s.getDouble(5), updatedAtMs = s.getLong(6),
                deletedAtMs = getNullableLong(s, 7), revisionMs = s.getLong(6),
                heartRateSummaryJson = getNullableText(s, 8)
            )
        }
    }
    val setLogs = mutableListOf<StoredSetLogSyncRecord>()
    c.prepare("SELECT $SET_LOG_SYNC_COLUMNS FROM set_logs").useStmt { s ->
        while (s.step()) {
            setLogs += readSetLogSyncRecord(s)
        }
    }
    val prs = mutableListOf<StoredPrSyncRecord>()
    c.prepare("SELECT id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms FROM personal_records").useStmt { s ->
        while (s.step()) {
            prs += StoredPrSyncRecord(
                id = s.getText(0), userId = s.getText(1), exerciseId = s.getText(2),
                oneRepMaxEst = s.getDouble(3), maxWeightLb = s.getDouble(4),
                updatedAt = s.getText(5), updatedAtMs = s.getLong(6)
            )
        }
    }
    val friends = mutableListOf<StoredFriendRecord>()
    c.prepare("SELECT id, user_id, npub, pubkey_hex, display_name, avatar_url, relays_json, last_seen_at, created_at, updated_at, updated_at_ms, deleted_at_ms FROM friends").useStmt { s ->
        while (s.step()) {
            friends += StoredFriendRecord(
                id = s.getText(0), userId = s.getText(1), npub = s.getText(2), pubkeyHex = s.getText(3),
                displayName = s.getText(4), avatarUrl = getNullableText(s, 5), relaysJson = getNullableText(s, 6),
                lastSeenAt = getNullableText(s, 7), createdAt = s.getText(8), updatedAt = s.getText(9),
                updatedAtMs = s.getLong(10), deletedAtMs = getNullableLong(s, 11)
            )
        }
    }
    RestoreBundleDto(
        version = 1,
        exportedAt = IsoTime.nowIso(),
        users = users,
        exercises = exercises,
        templates = templates,
        sessions = sessions,
        setLogs = setLogs,
        personalRecords = prs,
        friends = friends
    )
}
