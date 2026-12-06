package com.swonal.wear.sync

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.swonal.wear.net.WearSecureStore
import com.swonal.wear.service.SwonalWorkoutService
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearConnectionConfig
import com.swonal.wear.shared.WearDataPaths
import com.swonal.wear.shared.WorkoutSyncAck

/**
 * Receives messages pushed from the Android phone companion:
 * - `/swonal/config`: Updates Kiosk URL, API token, and Max HR securely on the watch.
 * - `/swonal/workout/ack`: Confirms a workout was written to Google Health Connect.
 */
class WearDataLayerListenerService : WearableListenerService() {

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

    private companion object {
        const val TAG = "WearDataLayerListener"
    }
}
