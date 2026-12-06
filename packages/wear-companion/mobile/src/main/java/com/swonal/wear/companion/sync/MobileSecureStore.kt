package com.swonal.wear.companion.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.swonal.wear.shared.DEFAULT_MAX_HR_BPM
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearConnectionConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
data class SyncedWorkoutLogEntry(
    val workoutId: String,
    val title: String,
    val syncedAtEpochMs: Long,
    val averageBpm: Int? = null,
    val totalCaloriesKcal: Double = 0.0,
    val recordCount: Int = 0
)

/**
 * Thread-safe local encrypted persistence on the phone companion (Android Keystore AES-256-GCM
 * for API token) and recent Google Health Connect sync log.
 */
class MobileSecureStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val storeLock = Any()

    fun loadConfig(): WearConnectionConfig = synchronized(storeLock) {
        val baseUrl = prefs.getString(KEY_BASE_URL, "") ?: ""
        val token = prefs.getString(KEY_API_TOKEN_ENC, null)?.let { decrypt(it) } ?: ""
        val maxHr = prefs.getInt(KEY_MAX_HR, DEFAULT_MAX_HR_BPM).coerceIn(110, 230)
        val autoStart = prefs.getBoolean(KEY_AUTO_START, true)
        WearConnectionConfig(
            baseUrl = baseUrl,
            apiToken = token,
            maxHrBpm = maxHr,
            autoStartWithKiosk = autoStart
        )
    }

    fun saveConfig(config: WearConnectionConfig) = synchronized(storeLock) {
        val editor = prefs.edit()
            .putString(KEY_BASE_URL, config.normalizedBaseUrl())
            .putInt(KEY_MAX_HR, config.maxHrBpm.coerceIn(110, 230))
            .putBoolean(KEY_AUTO_START, config.autoStartWithKiosk)
        if (config.apiToken.isBlank()) {
            editor.remove(KEY_API_TOKEN_ENC)
        } else {
            val encrypted = encrypt(config.apiToken)
            if (encrypted != null) {
                editor.putString(KEY_API_TOKEN_ENC, encrypted)
            } else {
                Log.e(TAG, "Failed to encrypt API token in Android Keystore; not saving plaintext")
            }
        }
        editor.apply()
    }

    fun loadSyncHistory(): List<SyncedWorkoutLogEntry> = synchronized(storeLock) {
        loadSyncHistoryLocked()
    }

    fun recordSyncedWorkout(entry: SyncedWorkoutLogEntry) = synchronized(storeLock) {
        val updated = (listOf(entry) + loadSyncHistoryLocked().filterNot { it.workoutId == entry.workoutId }).take(25)
        val json = SwonalWearJson.encodeToString(ListSerializer(SyncedWorkoutLogEntry.serializer()), updated)
        prefs.edit().putString(KEY_SYNC_HISTORY, json).apply()
    }

    private fun loadSyncHistoryLocked(): List<SyncedWorkoutLogEntry> {
        val raw = prefs.getString(KEY_SYNC_HISTORY, null) ?: return emptyList()
        return runCatching {
            SwonalWearJson.decodeFromString(ListSerializer(SyncedWorkoutLogEntry.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ct, 0, out, iv.size, ct.size)
        Base64.encodeToString(out, Base64.NO_WRAP)
    }.onFailure {
        Log.e(TAG, "Keystore encryption failed", it)
    }.getOrNull()

    private fun decrypt(encoded: String): String = runCatching {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        if (raw.size <= GCM_IV_LENGTH) return ""
        val iv = raw.copyOfRange(0, GCM_IV_LENGTH)
        val ct = raw.copyOfRange(GCM_IV_LENGTH, raw.size)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrDefault("")

    private companion object {
        const val TAG = "MobileSecureStore"
        const val PREFS_NAME = "swonal_mobile_companion_prefs"
        const val KEY_BASE_URL = "base_url"
        const val KEY_API_TOKEN_ENC = "api_token_enc"
        const val KEY_MAX_HR = "max_hr_bpm"
        const val KEY_AUTO_START = "auto_start_kiosk"
        const val KEY_SYNC_HISTORY = "sync_history_json"

        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "swonal_mobile_token_aes_key"
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH = 12
    }
}
