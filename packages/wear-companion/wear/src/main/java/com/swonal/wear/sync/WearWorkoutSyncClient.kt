package com.swonal.wear.sync

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.swonal.wear.shared.CompletedWorkoutPayload
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearDataPaths
import com.swonal.wear.shared.gzipCompress
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.encodeToString

/**
 * Transfers completed workout summaries from the Pixel Watch to the paired Android phone
 * companion via Wearable Data Layer `DataClient` + GZIP-compressed `Asset`.
 *
 * Using `DataClient` + `Asset` avoids `MessageClient`'s 100 KB payload ceiling (long lifting
 * sessions with thousands of PPG HR samples transfer reliably) and queues automatically even
 * when the phone is temporarily out of Bluetooth range.
 */
class WearWorkoutSyncClient(context: Context) {
    private val appContext = context.applicationContext

    suspend fun sendWorkoutToPhone(workout: CompletedWorkoutPayload): Boolean = runCatching {
        val jsonBytes = SwonalWearJson.encodeToString(workout).toByteArray(Charsets.UTF_8)
        val compressed = gzipCompress(jsonBytes)
        val asset = Asset.createFromBytes(compressed)

        val request = PutDataMapRequest.create("${WearDataPaths.WORKOUT_COMPLETED_PATH}/${workout.workoutId}").apply {
            dataMap.putString(WearDataPaths.WORKOUT_ID_KEY, workout.workoutId)
            dataMap.putLong("updated_at_ms", System.currentTimeMillis())
            dataMap.putAsset(WearDataPaths.WORKOUT_ASSET_KEY, asset)
        }.asPutDataRequest().setUrgent()

        Wearable.getDataClient(appContext).putDataItem(request).await()
        Log.i(TAG, "Queued workout ${workout.workoutId} (${compressed.size} bytes gz) via DataClient")
        true
    }.getOrElse { err ->
        Log.w(TAG, "Wearable DataClient sync failed for ${workout.workoutId}", err)
        false
    }

    suspend fun deleteSyncedWorkoutDataItem(workoutId: String) {
        runCatching {
            val uri = Uri.Builder()
                .scheme("wear")
                .path("${WearDataPaths.WORKOUT_COMPLETED_PATH}/$workoutId")
                .build()
            Wearable.getDataClient(appContext).deleteDataItems(uri).await()
        }
    }

    private companion object {
        const val TAG = "WearWorkoutSync"
    }
}
