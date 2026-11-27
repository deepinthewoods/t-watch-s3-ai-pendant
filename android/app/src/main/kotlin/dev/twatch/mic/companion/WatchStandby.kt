package dev.twatch.mic.companion

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import dev.twatch.mic.log.DebugLog
import androidx.core.content.ContextCompat
import dev.twatch.mic.ble.AndroidGattTransport
import dev.twatch.mic.sync.SyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps one *pending* `connectGatt(autoConnect = true)` to the paired watch while the app process is alive. With
 * autoConnect the Bluetooth controller itself watches for the watch's advertisement (accept-list based, no app-level
 * scan, negligible battery) and connects the moment the watch advertises after a crown press, without any app code
 * running first. When the link comes up we start [SyncService], which adopts this already-connected transport
 * ([take]) instead of connecting from scratch.
 *
 * It complements, not replaces, the CompanionDeviceManager presence callback: when the process is dead only CDM can
 * wake the app. If the standby link comes up while the app is in the background and Android refuses the foreground
 * service start, the connection is simply held until the CDM callback (which is exempt) starts the service and adopts it.
 */
class WatchStandby(context: Context) {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var transport: AndroidGattTransport? = null
    private var address: String? = null

    /** Starts (or keeps) the pending connection to [watchAddress]. Safe to call repeatedly. */
    @Synchronized
    fun arm(watchAddress: String) {
        if (transport != null && address == watchAddress) return
        disarm()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) return
        val t = AndroidGattTransport(context, adapter.getRemoteDevice(watchAddress))
        t.linkListener = { up ->
            DebugLog.i(LATENCY_TAG, "standby link ${if (up) "UP" else "down"} at elapsed=${SystemClock.elapsedRealtime()}")
            if (up) SyncService.start(context, "standby link up")
        }
        t.beginAutoConnect()
        transport = t
        address = watchAddress
        DebugLog.i(LATENCY_TAG, "standby armed (autoConnect) for $watchAddress")
    }

    /** True if the pending link is currently connected (and not yet adopted by a session). */
    @Synchronized
    fun isLinkUp(): Boolean = transport?.isLinkUp == true

    /** Re-arms after [delayMs] (lets the watch finish its session and go back to sleep first). */
    fun armLater(watchAddress: String, delayMs: Long = 5_000) {
        scope.launch {
            delay(delayMs)
            arm(watchAddress)
        }
    }

    /** Hands the pending (possibly already connected) transport to a session; the caller must `adopt()` it. */
    @Synchronized
    fun take(): AndroidGattTransport? {
        val t = transport
        transport = null
        address = null
        t?.linkListener = null
        return t
    }

    @Synchronized
    fun disarm() {
        val t = transport ?: return
        transport = null
        address = null
        t.linkListener = null
        scope.launch { t.disconnect() }
    }

    private companion object {
        const val LATENCY_TAG = "TWatchLatency"
    }
}
