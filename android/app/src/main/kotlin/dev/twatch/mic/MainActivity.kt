package dev.twatch.mic

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.twatch.mic.companion.CompanionHelper
import dev.twatch.mic.data.Wav
import dev.twatch.mic.sync.SyncService
import dev.twatch.mic.ui.ClipPlayer
import dev.twatch.mic.ui.MainScreen
import dev.twatch.mic.ui.MainScreenActions
import dev.twatch.mic.ui.TWatchTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var companion: CompanionHelper
    private val player = ClipPlayer()

    private var permissionsGranted by mutableStateOf(false)
    private var associated by mutableStateOf(false)
    private var notice by mutableStateOf<String?>(null)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshState()
            app.transcriber.resumePending()
        }

    private val associationLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                // The association is created by the system; read it back and start observing presence.
                companion.refreshPresenceObservation()
            } else {
                notice = "Pairing was cancelled."
            }
            refreshState()
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(::importWav) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        companion = CompanionHelper(this)
        refreshState()
        handleDebugIntent(intent)
        setContent {
            TWatchTheme {
                MainScreen(
                    app = app,
                    player = player,
                    permissionsGranted = permissionsGranted,
                    associated = associated,
                    notice = notice,
                    actions = object : MainScreenActions {
                        override fun requestPermissions() = permissionLauncher.launch(REQUIRED_PERMISSIONS)
                        override fun pairWatch() = startPairing()
                        override fun unpairWatch() {
                            app.standby.disarm()
                            companion.disassociate()
                            refreshState()
                        }
                        override fun syncNow() = SyncService.start(this@MainActivity, "manual")
                        override fun importWav() =
                            importLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "audio/*", "*/*"))
                        override fun retry(id: String) = app.transcriber.enqueue(id)
                        override fun dismissNotice() {
                            notice = null
                        }
                        override fun repairWatch() = repair()
                        override fun retranscribeAll() = app.transcriber.retranscribeAll()
                        override fun deleteClip(id: String) {
                            if (player.playingId.value == id) player.stop()
                            app.repo.delete(id)
                        }
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        refreshState()
        app.repo.reloadFromDisk() // never show a stale snapshot, whatever wrote the index while we were away
        if (associated && permissionsGranted) companion.watchAddress()?.let { app.standby.arm(it) }
        if (associated) companion.refreshPresenceObservation()
        app.transcriber.resumePending()
    }

    override fun onStop() {
        player.stop()
        super.onStop()
    }

    private fun refreshState() {
        permissionsGranted = REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        associated = companion.isAssociated()
    }

    /** The watch lost its side of the bond: drop ours, forget the association, and pair again. */
    private fun repair() {
        val address = companion.watchAddress()
        val removed = address?.let { companion.removeBond(it) } ?: true
        companion.disassociate()
        app.syncState.update { it.copy(needsRepair = false, error = null) }
        refreshState()
        if (removed) {
            lifecycleScope.launch {
                delay(1000) // let the bond removal settle before a new association
                startPairing()
            }
        } else {
            notice = "Could not remove the old bond automatically. " +
                "Forget \"TWatchMic\" in Bluetooth settings, then tap Pair watch."
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    /** Debug builds only: `adb shell am start -n dev.twatch.mic/.MainActivity --ez retranscribe_all true`. */
    private fun handleDebugIntent(intent: Intent?) {
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable && intent?.getBooleanExtra("retranscribe_all", false) == true) {
            intent.removeExtra("retranscribe_all")
            app.transcriber.retranscribeAll()
        }
        // `--es simulate_live w6`: replays a stored clip through the live pipeline in real time, as if the watch were
        // streaming it (growing clip), so live transcription and its latency can be tested without the watch.
        val simulate = if (debuggable) intent?.getStringExtra("simulate_live") else null
        if (simulate != null) {
            intent?.removeExtra("simulate_live")
            lifecycleScope.launch(Dispatchers.Default) { simulateLive(simulate) }
        }
    }

    private suspend fun simulateLive(clipId: String) {
        val record = app.repo.find(clipId) ?: return
        val bytes = app.repo.rawFile(record).readBytes()
        val info = Wav.parse(bytes) ?: return
        val pcm = bytes.copyOfRange(info.dataOffset, info.dataOffset + info.dataLength)
        val seq = 9000L + System.currentTimeMillis() % 1000
        val live = app.live
        live.onLinkUp()
        live.onBegin(seq, record.sampleRate.toLong(), growing = true)
        live.onFirstData(seq)
        var pos = 0
        while (pos < pcm.size) {
            val n = minOf(508, pcm.size - pos)
            live.onData(seq, pcm.copyOfRange(pos, pos + n))
            pos += n
            delay(508 * 1000L / 32_000) // real time: 32 KB/s
        }
        live.onEnd(seq)
        val id = app.repo.sinkFor("SIM").saveClip(
            dev.twatch.mic.ble.ReceivedClip(seq, record.sampleRate.toLong(), 0, pcm),
        )
        if (id != null) live.onSaved(seq, id)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDebugIntent(intent)
    }

    private fun startPairing() {
        notice = null
        companion.associate(
            onPending = { sender -> associationLauncher.launch(IntentSenderRequest.Builder(sender).build()) },
            onCreated = { refreshState() },
            onError = { notice = "Pairing failed: ${it ?: "unknown error"}" },
        )
    }

    private fun importWav(uri: Uri) {
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { importWavBlocking(uri) }.getOrElse { "Import failed: ${it.message}" }
            }
            notice = error
        }
    }

    /** Returns an error message, or null on success. */
    private suspend fun importWavBlocking(uri: Uri): String? {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return "Could not open the file"
        val info = Wav.parse(bytes) ?: return "Not a WAV file"
        if (!info.isPcm || info.bitsPerSample != 16 || info.channels != 1 || info.sampleRate != 16000) {
            return "Need 16 kHz, mono, 16-bit PCM WAV " +
                "(got ${info.sampleRate} Hz, ${info.channels} ch, ${info.bitsPerSample}-bit)"
        }
        val len = info.dataLength and 1.inv() // whole samples only
        if (len == 0) return "The WAV contains no audio"
        val record = app.repo.addImported(bytes.copyOfRange(info.dataOffset, info.dataOffset + len), 16000)
        withContext(Dispatchers.Main) { app.transcriber.enqueue(record.id) }
        return null
    }

    override fun onDestroy() {
        player.stop()
        super.onDestroy()
    }

    private companion object {
        // RECORD_AUDIO: the platform RecognitionService demands it from the caller, even when audio is supplied.
        val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.RECORD_AUDIO,
        )
    }
}
