package com.swonal.wear.sync

import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.swonal.wear.net.WearSecureStore
import com.swonal.wear.service.SwonalWorkoutService
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearConnectionConfig
import com.swonal.wear.shared.WearDataPaths
import com.swonal.wear.shared.WorkoutSyncAck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.FileOutputStream

/**
 * Receives messages & file streams pushed from the Android phone companion:
 * - `/swonal/config`: Updates Kiosk URL, API token, and Max HR securely on the watch.
 * - `/swonal/workout/ack`: Confirms a workout was written to Google Health Connect.
 * - `/swonal/apk/install` (ChannelClient): Receives a matching-version Wear OS APK streamed
 *   from the phone and launches the Wear OS package installer.
 */
class WearDataLayerListenerService : WearableListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val store = WearSecureStore(this)
        val payload = String(messageEvent.data, Charsets.UTF_8)
        when (messageEvent.path) {
            WearDataPaths.CONFIG_PATH -> {
                val incoming = runCatching {
                    SwonalWearJson.decodeFromString(WearConnectionConfig.serializer(), payload)
                }.getOrNull() ?: return
                store.saveConfig(incoming)
                SwonalWorkoutService.notifyConfigUpdated(incoming)
                Log.i(TAG, "Updated Swonal Kiosk config from phone companion")
            }
            WearDataPaths.WORKOUT_ACK_PATH -> {
                val ack = runCatching {
                    SwonalWearJson.decodeFromString(WorkoutSyncAck.serializer(), payload)
                }.getOrNull() ?: return
                store.markWorkoutSynced(ack.workoutId)
                SwonalWorkoutService.notifyWorkoutSynced(ack.workoutId)
                Log.i(TAG, "Confirmed Health Connect sync for workout ${ack.workoutId}")
            }
        }
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != WearDataPaths.APK_INSTALL_CHANNEL_PATH) return
        serviceScope.launch {
            val channelClient = Wearable.getChannelClient(applicationContext)
            val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
            val tmpFile = File(updatesDir, "swonal-wear-incoming.apk.tmp")
            val finalFile = File(updatesDir, "swonal-wear-incoming.apk")
            runCatching { tmpFile.delete() }
            runCatching { finalFile.delete() }
            try {
                channelClient.getInputStream(channel).await().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_APK_BYTES) {
                                throw IllegalStateException("Incoming Wear APK exceeds safety size cap")
                            }
                            output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                }
                if (!isValidApkFile(tmpFile)) {
                    Log.w(TAG, "Rejected invalid Wear APK stream from phone")
                    runCatching { tmpFile.delete() }
                    return@launch
                }
                if (!tmpFile.renameTo(finalFile)) {
                    tmpFile.copyTo(finalFile, overwrite = true)
                    runCatching { tmpFile.delete() }
                }
                val contentUri = FileProvider.getUriForFile(
                    applicationContext,
                    "${applicationContext.packageName}.updateprovider",
                    finalFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(installIntent)
                Log.i(TAG, "Launched Wear package installer for streamed APK (${finalFile.length()} bytes)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to receive or launch pushed Wear APK: ${e.message}")
                runCatching { tmpFile.delete() }
            } finally {
                runCatching { channelClient.close(channel).await() }
            }
        }
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1024L) return false
        return runCatching {
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) == 4 } &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        }.getOrDefault(false)
    }

    private companion object {
        const val TAG = "WearDataLayerListener"
        const val MAX_APK_BYTES = 150L * 1024L * 1024L
    }
}
