package com.swonal.wear.companion.sync

import android.content.Context
import com.google.android.gms.wearable.Wearable
import com.swonal.wear.shared.SwonalWearJson
import com.swonal.wear.shared.WearConnectionConfig
import com.swonal.wear.shared.WearDataPaths
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.encodeToString

/**
 * Pushes Swonal Kiosk connection settings (URL, optional API token, Max HR, auto-start flag)
 * from the Android phone companion to paired Pixel Watch(es) over Wearable Data Layer.
 */
class PhoneConfigSync(context: Context) {
    private val appContext = context.applicationContext

    suspend fun pushConfigToWatch(config: WearConnectionConfig): Result<Int> = runCatching {
        val nodes = Wearable.getNodeClient(appContext).connectedNodes.await()
        if (nodes.isEmpty()) {
            throw IllegalStateException("No connected Pixel Watch found. Make sure your watch is paired via Bluetooth.")
        }
        val bytes = SwonalWearJson.encodeToString(config).toByteArray(Charsets.UTF_8)
        val messageClient = Wearable.getMessageClient(appContext)
        var sentCount = 0
        for (node in nodes) {
            messageClient.sendMessage(node.id, WearDataPaths.CONFIG_PATH, bytes).await()
            sentCount++
        }
        sentCount
    }
}
