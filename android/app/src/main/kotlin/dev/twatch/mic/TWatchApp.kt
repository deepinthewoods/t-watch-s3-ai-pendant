package dev.twatch.mic

import android.app.Application
import android.content.Context
import android.os.SystemClock
import dev.twatch.mic.asr.Transcriber
import dev.twatch.mic.companion.CompanionHelper
import dev.twatch.mic.companion.WatchStandby
import dev.twatch.mic.data.ClipRepository
import dev.twatch.mic.live.LiveClipCoordinator
import dev.twatch.mic.log.DebugLog
import dev.twatch.mic.sync.SyncManager
import dev.twatch.mic.sync.SyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/** Process-wide singletons. Kept deliberately simple (no DI framework). */
class TWatchApp : Application() {
    /** Main-thread scope for things that must run on the UI thread (SpeechRecognizer). */
    val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var repo: ClipRepository
        private set
    lateinit var transcriber: Transcriber
        private set
    lateinit var live: LiveClipCoordinator
        private set
    lateinit var standby: WatchStandby
        private set
    val syncState = SyncState()
    lateinit var sync: SyncManager
        private set

    override fun onCreate() {
        super.onCreate()
        DebugLog.init(File(filesDir, "debug.log")) { SystemClock.elapsedRealtime() }
        DebugLog.i("TWatchApp", "=== process start pid=${android.os.Process.myPid()} ===")
        repo = ClipRepository(File(filesDir, "data"))
        transcriber = Transcriber(this, repo, mainScope)
        live = LiveClipCoordinator(repo, transcriber, mainScope)
        standby = WatchStandby(this)
        sync = SyncManager(this)
        transcriber.resumePending()
        transcriber.warmUp() // resolve the recognizer language now so the first live clip starts instantly
        // Keep a pending autoConnect link to the paired watch whenever this process is alive.
        CompanionHelper(this).watchAddress()?.let { standby.arm(it) }
        // Condition any clips stored before audio processing existed (or by an older algorithm version).
        mainScope.launch(Dispatchers.IO) { repo.reprocessStale() }
    }
}

val Context.app: TWatchApp get() = applicationContext as TWatchApp
