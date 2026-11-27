package dev.twatch.mic.companion

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import dev.twatch.mic.log.DebugLog
import androidx.annotation.RequiresApi
import dev.twatch.mic.sync.SyncService

/**
 * Woken by the system when the associated watch starts advertising (even if the app isn't running).
 * API 33 calls onDeviceAppeared(String), API 34+ onDeviceAppeared(AssociationInfo), API 36 onDevicePresenceEvent;
 * every path just starts the (idempotent) sync service, so receiving more than one callback is harmless.
 */
class WatchPresenceService : CompanionDeviceService() {

    @Deprecated("API 33 callback")
    override fun onDeviceAppeared(address: String) {
        DebugLog.i(TAG, "onDeviceAppeared(address=$address)")
        logPresence(); SyncService.start(this, "watch appeared")
    }

    @Deprecated("API 34 callback")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        DebugLog.i(TAG, "onDeviceAppeared(association=${associationInfo.id})")
        logPresence(); SyncService.start(this, "watch appeared")
    }

    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        DebugLog.i(TAG, "onDevicePresenceEvent(${event.event})")
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED ||
            event.event == DevicePresenceEvent.EVENT_BT_CONNECTED
        ) {
            logPresence(); SyncService.start(this, "watch appeared")
        }
    }

    @Deprecated("API 33 callback")
    override fun onDeviceDisappeared(address: String) = Unit

    @Deprecated("API 34 callback")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) = Unit

    private fun logPresence() {
        DebugLog.i("TWatchLatency", "CDM presence callback at elapsed=${android.os.SystemClock.elapsedRealtime()}")
    }

    private companion object {
        const val TAG = "WatchPresence"
    }
}
