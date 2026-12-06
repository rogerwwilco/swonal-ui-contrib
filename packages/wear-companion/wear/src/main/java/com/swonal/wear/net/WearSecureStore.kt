package com.swonal.wear.net

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.swonal.wear.shared.CompletedWorkoutPayload
import com.swonal.wear.shared.DEFAULT_MAX_HR_BPM
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearConnectionConfig
import kotlinx.serialization.builtins.ListSerializer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Thread-safe local encrypted persistence for Wear OS connection settings (API token protected with
 * Android Keystore AES-256-GCM) and offline pending workouts awaiting Google Health Connect sync.
 */
class WearSecureStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val storeLock = Any()

    fun loadConfig(): WearConnectionConfig = synchronized(storeLock) {
        val baseUrl = prefs.getString(KEY_BASE_URL, "") ?: ""
        val encryptedToken = prefs.getString(KEY_API_TOKEN_ENC, null)
        val token = encryptedToken?.let { decryptToken(it) } ?: ""
        val maxHr = prefs.getInt(KEY_MAX_HR, DEFAULT_MAX_HR_BPM).coerceIn(110, 230)
        val autoStart = prefs.getBoolean(KEY_AUTO_START, true)
        val sensorName = prefs.getString(KEY_SENSOR_NAME, "Pixel Watch") ?: "Pixel Watch"
        WearConnectionConfig(
            baseUrl = baseUrl,
            apiToken = token,
            maxHrBpm = maxHr,
            autoStartWithKiosk = autoStart,
            sensorName = sensorName
        )
    }

    fun saveConfig(config: WearConnectionConfig) = synchronized(storeLock) {
        val editor = prefs.edit()
            .putString(KEY_BASE_URL, config.normalizedBaseUrl())
            .putInt(KEY_MAX_HR, config.maxHrBpm.coerceIn(110, 230))
            .putBoolean(KEY_AUTO_START, config.autoStartWithKiosk)
            .putString(KEY_SENSOR_NAME, config.sensorName.ifBlank { "Pixel Watch" })

        if (config.apiToken.isBlank()) {
            editor.remove(KEY_API_TOKEN_ENC)
        } else {
            val encrypted = encryptToken(config.apiToken)
            if (encrypted != null) {
                editor.putString(KEY_API_TOKEN_ENC, encrypted)
            } else {
                Log.e(TAG, "Failed to encrypt API token in Android Keystore; not saving plaintext")
            }
        }
        editor.apply()
    }

    fun loadPendingWorkouts(): List<CompletedWorkoutPayload> = synchronized(storeLock) {
        loadPendingWorkoutsLocked()
    }

    fun enqueuePendingWorkout(workout: CompletedWorkoutPayload) = synchronized(storeLock) {
        val current = loadPendingWorkoutsLocked().filterNot { it.workoutId == workout.workoutId }
        val bounded = (current + workout).takeLast(MAX_PENDING_WORKOUTS)
        savePendingWorkoutsLocked(bounded)
    }

    fun markWorkoutSynced(workoutId: String) = synchronized(storeLock) {
        val remaining = loadPendingWorkoutsLocked().filterNot { it.workoutId == workoutId }
        savePendingWorkoutsLocked(remaining)
    }

    private fun loadPendingWorkoutsLocked(): List<CompletedWorkoutPayload> {
        val raw = prefs.getString(KEY_PENDING_WORKOUTS, null) ?: return emptyList()
        return runCatching {
            SwonalWearJson.decodeFromString(ListSerializer(CompletedWorkoutPayload.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun savePendingWorkoutsLocked(list: List<CompletedWorkoutPayload>) {
        val json = SwonalWearJson.encodeToString(ListSerializer(CompletedWorkoutPayload.serializer()), list)
        prefs.edit().putString(KEY_PENDING_WORKOUTS, json).apply()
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

    private fun encryptToken(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        Base64.encodeToString(combined, Base64.NO_WRAP)
    }.onFailure {
        Log.e(TAG, "Keystore encryption failed", it)
    }.getOrNull()

    private fun decryptToken(encoded: String): String = runCatching {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        if (combined.size <= GCM_IV_LENGTH) return ""
        val iv = combined.copyOfRange(0, GCM_IV_LENGTH)
        val ciphertext = combined.copyOfRange(GCM_IV_LENGTH, combined.size)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }.getOrDefault("")

    private companion object {
        const val TAG = "WearSecureStore"
        const val PREFS_NAME = "swonal_wear_secure_prefs"
        const val KEY_BASE_URL = "base_url"
        const val KEY_API_TOKEN_ENC = "api_token_enc"
        const val KEY_MAX_HR = "max_hr_bpm"
        const val KEY_AUTO_START = "auto_start_kiosk"
        const val KEY_SENSOR_NAME = "sensor_name"
        const val KEY_PENDING_WORKOUTS = "pending_workouts_json"
        const val MAX_PENDING_WORKOUTS = 20

        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "swonal_wear_token_aes_key"
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH = 12
    }
}
