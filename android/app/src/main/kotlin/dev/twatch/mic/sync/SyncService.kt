package dev.twatch.mic.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.content.ContextCompat
import dev.twatch.mic.MainActivity
import dev.twatch.mic.app
import dev.twatch.mic.log.DebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Foreground service (type connectedDevice) wrapped around [SyncManager]'s work: it gives the process foreground
 * priority and a notification while a sync / the transcription it triggered runs, and stops when that is over. It
 * does not do the transfer itself, so a refused foreground start (Android restricts them from the background) can
 * never delay or prevent a session; see [start].
 *
 * Declared type: connectedDevice only. No microphone type: the app never records, and the recognizer is fed from
 * files / the watch stream.
 */
class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        try {
            startForeground(
                NOTIFICATION_ID,
                notification("Connecting to the watch..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            DebugLog.i(TAG, "foreground service started")
        } catch (e: Exception) { // e.g. ForegroundServiceStartNotAllowedException, SecurityException
            DebugLog.e(TAG, "cannot start foreground (sync continues without it)", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!app.sync.active.value) {
            // the run that asked for us already finished (or never started): nothing to wrap
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        app.sync.notifier = ::notify
        scope.launch {
            app.sync.active.first { !it }
            app.sync.notifier = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            DebugLog.i(TAG, "foreground service stopped")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notify(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Watch sync", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("TWatch Mic")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val TAG = "SyncService"
        private const val CHANNEL_ID = "sync"
        private const val NOTIFICATION_ID = 1

        /**
         * The single entry point for "a link to the watch exists / the user asked for a sync".
         *
         * 1. Starts the transfer immediately via [SyncManager] (idempotent) - this does not depend on the foreground
         *    service, so the session (and START) begin in the same moment the link comes up even when Android refuses
         *    a background foreground-service start.
         * 2. Then asks for the foreground service on a best-effort basis (notification + process priority).
         */
        fun start(context: Context, reason: String) {
            DebugLog.i(TAG, "start requested: $reason")
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                context.app.syncState.update { it.copy(error = "Bluetooth permission not granted") }
                DebugLog.w(TAG, "BLUETOOTH_CONNECT not granted")
                return
            }
            context.app.sync.start(reason)
            try {
                ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java))
            } catch (e: Exception) {
                DebugLog.e(TAG, "startForegroundService refused for '$reason' (session runs without it)", e)
            }
        }
    }
}
