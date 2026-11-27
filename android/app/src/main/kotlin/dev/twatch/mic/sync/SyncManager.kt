package dev.twatch.mic.sync

import android.content.Context
import android.bluetooth.BluetoothManager
import dev.twatch.mic.TWatchApp
import dev.twatch.mic.ble.AndroidGattTransport
import dev.twatch.mic.ble.SessionObserver
import dev.twatch.mic.ble.SessionOutcome
import dev.twatch.mic.ble.SessionPhase
import dev.twatch.mic.ble.SessionResult
import dev.twatch.mic.ble.TransferSession
import dev.twatch.mic.ble.WatchInfo
import dev.twatch.mic.companion.CompanionHelper
import dev.twatch.mic.log.DebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs transfer sessions against the watch. It lives in the application (not in [SyncService]) so that a session can
 * start the instant a link exists, no matter whether Android lets us promote the process with a foreground service
 * from the background: the standby link coming up, the CompanionDeviceManager presence callback and the "Sync now"
 * button all call [start], which returns at once if a run is already in progress. The foreground service is only a
 * notification and a process-priority hint wrapped around this work.
 */
class SyncManager(private val app: TWatchApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = AtomicBoolean(false)

    private val _active = MutableStateFlow(false)
    /** True from the start of a run until its sessions AND the transcription it triggered are finished. */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    /** Set by [SyncService] while it is in the foreground, to mirror status into its notification. */
    @Volatile var notifier: ((String) -> Unit)? = null

    private val context: Context get() = app

    /** Starts a run unless one is in progress. Returns true if this call started it. */
    fun start(reason: String): Boolean {
        if (!running.compareAndSet(false, true)) {
            DebugLog.i(TAG, "start($reason): already running, ignored")
            return false
        }
        DebugLog.i(TAG, "start($reason): running now")
        _active.value = true
        scope.launch {
            try {
                runSync()
                // The transfer is over; the UI derives the transcription status itself from the repository.
                app.syncState.update { it.copy(running = false, status = "Idle") }
                awaitTranscription()
            } catch (t: Throwable) {
                DebugLog.e(TAG, "run failed", t)
                app.syncState.update { it.copy(running = false, status = "Idle", error = "Sync failed: ${t.message}") }
            } finally {
                running.set(false)
                _active.value = false
                DebugLog.i(TAG, "run finished")
            }
            // A standby link that came up while this run was busy was ignored by start(). If it is still up now it
            // would sit idle (the watch only streams after START) and nothing would ever trigger a session for it.
            if (app.standby.isLinkUp()) {
                DebugLog.i(TAG, "standby link is up after the run; starting another session for it")
                SyncService.start(context, "standby link still up after run")
            }
        }
        return true
    }

    private suspend fun runSync() {
        val state = app.syncState
        val repo = app.repo
        state.update { SyncUiState(running = true, status = "Connecting...") }

        val address = CompanionHelper(context).watchAddress()
        if (address == null) {
            state.update { it.copy(running = false, status = "Idle", error = "No watch paired") }
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            state.update { it.copy(running = false, status = "Idle", error = "Bluetooth is off") }
            return
        }
        val device = adapter.getRemoteDevice(address)

        val observer = object : SessionObserver {
            override fun onPhase(phase: SessionPhase) {
                if (phase == SessionPhase.CONFIGURING) app.live.onLinkUp()
                val text = when (phase) {
                    SessionPhase.CONNECTING -> "Connecting..."
                    SessionPhase.CONFIGURING -> "Setting up the link..."
                    SessionPhase.TRANSFERRING -> "Transferring clips..."
                    SessionPhase.FINISHING -> "Finishing..."
                }
                publish(text)
            }

            override fun onInfo(info: WatchInfo) = repo.recordInfo(info)

            override fun onIncompatibleWatch(protocolVersion: Int) = repo.recordIncompatible(protocolVersion)

            override fun onClipProgress(seq: Long, receivedBytes: Long, totalBytes: Long) {
                if (totalBytes > 0) {
                    publish("Receiving clip $seq (${(receivedBytes * 100 / totalBytes).toInt()}%)")
                } else {
                    publish("Receiving live clip $seq (${receivedBytes / BYTES_PER_SECOND} s)")
                }
            }

            override fun onClipBegin(seq: Long, sampleRate: Long, growing: Boolean, startUnixSeconds: Long) =
                app.live.onBegin(seq, sampleRate, growing)

            override fun onClipFirstData(seq: Long) = app.live.onFirstData(seq)
            override fun onClipData(seq: Long, pcm: ByteArray) = app.live.onData(seq, pcm)
            override fun onClipEnd(seq: Long) = app.live.onEnd(seq)
            override fun onClipAborted(seq: Long) = app.live.onAborted(seq)
            override fun onClipSaved(seq: Long, localId: String) = app.live.onSaved(seq, localId)

            override fun onWatchError(code: Int) {
                DebugLog.w(TAG, "watch reported error $code")
            }
        }

        var result: SessionResult
        var attempt = 0
        do {
            attempt++
            // The first attempt adopts the pending autoConnect link if there is one (already connected = no connect delay).
            var standby = if (attempt == 1) app.standby.take() else null
            if (standby != null && !standby.isLinkUp) {
                // The pending autoConnect hasn't connected yet. We were woken because the watch is advertising right
                // now, and a direct connect is much faster than waiting for the controller's slow background scan.
                DebugLog.i(TAG, "standby link not up; dropping it and connecting directly")
                val dropped = standby
                scope.launch { dropped.disconnect() }
                standby = null
            }
            DebugLog.i(TAG, "session attempt $attempt starting (adopting live standby link: ${standby != null})")
            val transport = standby?.also { it.adopt() } ?: AndroidGattTransport(context, device)
            result = TransferSession(transport, repo.sinkFor(address), observer, log = { DebugLog.i("TWatchSession", it) }).run()
            DebugLog.i(TAG, "session attempt $attempt result: $result")
            // A link that dropped mid-transfer is worth another go: unacknowledged clips are simply re-sent.
        } while (result.outcome == SessionOutcome.DISCONNECTED && !result.suspectedStaleBond && attempt < MAX_ATTEMPTS)

        app.live.abortAll() // anything still open at this point was discarded
        app.standby.armLater(address) // pending autoConnect for the next press

        if (result.success) {
            repo.recordSyncCompleted(result.clipsSaved)
            val msg = when {
                result.message != null -> "Synced ${result.clipsSaved} clip(s); ${result.message}"
                result.clipsGivenUp > 0 -> "Synced; ${result.clipsGivenUp} clip(s) failed verification"
                result.clipsSaved > 0 -> "Synced ${result.clipsSaved} clip(s)"
                else -> "Synced (nothing new)"
            }
            state.update { it.copy(status = msg, error = null) }
        } else if (result.suspectedStaleBond) {
            state.update {
                it.copy(status = "Idle", needsRepair = true, error = "Watch forgot its pairing - tap to re-pair")
            }
        } else {
            val why = result.message ?: result.outcome.name
            state.update { it.copy(status = "Idle", error = "Sync failed: $why") }
        }
    }

    /** Keeps the run (and so the foreground service / process) alive until new clips are transcribed. */
    private suspend fun awaitTranscription() {
        val transcriber = app.transcriber
        if (!transcriber.busy.value && app.live.active.value == 0) return
        notifier?.invoke("Transcribing clips...") // notification only: the UI status line is computed from the queue
        withTimeoutOrNull(TRANSCRIPTION_WAIT_MS) {
            app.live.active.first { it == 0 }
            transcriber.busy.first { !it }
        }
    }

    private fun publish(text: String) {
        app.syncState.update { it.copy(running = true, status = text) }
        notifier?.invoke(text)
    }

    private companion object {
        const val TAG = "SyncManager"
        const val BYTES_PER_SECOND = 32_000L // 16 kHz, 16-bit, mono
        const val MAX_ATTEMPTS = 3
        const val TRANSCRIPTION_WAIT_MS = 30 * 60 * 1000L
    }
}
