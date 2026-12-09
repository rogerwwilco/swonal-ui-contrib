package com.swonal.wear.companion.sync

import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import com.swonal.wear.companion.health.HealthConnectManager
import com.swonal.wear.shared.CompletedWorkoutPayload
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearDataPaths
import com.swonal.wear.shared.WorkoutSyncAck
import com.swonal.wear.shared.gzipDecompress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString

/**
 * Listens for completed Swonal workouts sent from the Pixel Watch over Wearable Data Layer
 * (`DataClient` GZIP `Asset` for arbitrary workout lengths, plus `MessageClient` fallback),
 * writes them idempotently into Google Health Connect synchronously on the GMS binder thread
 * (so GMS does not unbind and cancel mid-flight), and sends an ACK back to the watch.
 */
class PhoneWearListenerService : WearableListenerService() {

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val pendingWorkouts = mutableListOf<Pair<String?, CompletedWorkoutPayload>>()
        for (event in dataEvents) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val uri = event.dataItem.uri
            val path = uri.path ?: continue
            if (!path.startsWith(WearDataPaths.WORKOUT_COMPLETED_PATH)) continue

            val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
            val asset = dataMap.getAsset(WearDataPaths.WORKOUT_ASSET_KEY) ?: continue
            val payload = runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeout(15_000L) {
                        val fd = Wearable.getDataClient(this@PhoneWearListenerService)
                            .getFdForAsset(asset)
                            .await()
                        fd.inputStream.use { input ->
                            val compressed = input.readBytes()
                            val json = String(gzipDecompress(compressed), Charsets.UTF_8)
                            SwonalWearJson.decodeFromString(CompletedWorkoutPayload.serializer(), json)
                        }
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed reading workout asset from $path", err)
            }.getOrNull() ?: continue

            pendingWorkouts += uri.host to payload
        }

        for ((sourceNodeId, payload) in pendingWorkouts) {
            processCompletedWorkoutBlocking(sourceNodeId, payload)
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != WearDataPaths.WORKOUT_COMPLETED_PATH) return
        val raw = String(messageEvent.data, Charsets.UTF_8)
        val payload = runCatching {
            SwonalWearJson.decodeFromString(CompletedWorkoutPayload.serializer(), raw)
        }.getOrNull() ?: return

        processCompletedWorkoutBlocking(messageEvent.sourceNodeId, payload)
    }

    private fun processCompletedWorkoutBlocking(sourceNodeId: String?, payload: CompletedWorkoutPayload) {
        runBlocking(Dispatchers.IO) {
            runCatching {
                withTimeout(25_000L) {
                    val hc = HealthConnectManager(this@PhoneWearListenerService)
                    val store = MobileSecureStore(this@PhoneWearListenerService)
                    hc.writeCompletedWorkout(payload)
                        .onSuccess { recordCount ->
                            val now = System.currentTimeMillis()
                            store.recordSyncedWorkout(
                                SyncedWorkoutLogEntry(
                                    workoutId = payload.workoutId,
                                    title = payload.title,
                                    syncedAtEpochMs = now,
                                    averageBpm = payload.averageBpm,
                                    totalCaloriesKcal = payload.totalCaloriesKcal,
                                    recordCount = recordCount
                                )
                            )
                            sendAckToWatch(sourceNodeId, payload.workoutId, now)
                            Log.i(TAG, "Wrote $recordCount Health Connect records for workout ${payload.workoutId}")
                        }
                        .onFailure { err ->
                            Log.w(TAG, "Failed writing workout ${payload.workoutId} to Health Connect: ${err.message}")
                        }
                }
            }.onFailure { err ->
                Log.w(TAG, "Timed out or failed processing workout ${payload.workoutId}", err)
            }
        }
    }

    private suspend fun sendAckToWatch(sourceNodeId: String?, workoutId: String, syncedAtMs: Long) {
        val ackBytes = SwonalWearJson.encodeToString(
            WorkoutSyncAck(workoutId = workoutId, syncedAtEpochMs = syncedAtMs)
        ).toByteArray(Charsets.UTF_8)

        val messageClient = Wearable.getMessageClient(this)
        val targets = if (!sourceNodeId.isNullOrBlank()) {
            listOf(sourceNodeId)
        } else {
            runCatching {
                Wearable.getNodeClient(this).connectedNodes.await().map { it.id }
            }.getOrDefault(emptyList())
        }
        for (nodeId in targets) {
            runCatching {
                messageClient.sendMessage(nodeId, WearDataPaths.WORKOUT_ACK_PATH, ackBytes).await()
            }
        }
    }

    private companion object {
        const val TAG = "PhoneWearListener"
    }
}
