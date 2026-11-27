package dev.twatch.mic.ui

import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.twatch.mic.TWatchApp
import dev.twatch.mic.ble.WatchInfo
import dev.twatch.mic.data.ClipRecord
import dev.twatch.mic.data.TranscriptionStatus
import dev.twatch.mic.data.WatchStatus
import dev.twatch.mic.sync.SyncUiState
import java.text.DateFormat
import java.util.Date
import java.util.Locale

interface MainScreenActions {
    fun requestPermissions()
    fun pairWatch()
    fun unpairWatch()
    fun syncNow()
    fun importWav()
    fun retry(id: String)
    fun dismissNotice()
    fun repairWatch()
    fun retranscribeAll()
    fun deleteClip(id: String)
}

@Composable
fun TWatchTheme(content: @Composable () -> Unit) {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme: ColorScheme = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun MainScreen(
    app: TWatchApp,
    player: ClipPlayer,
    permissionsGranted: Boolean,
    associated: Boolean,
    notice: String?,
    actions: MainScreenActions,
) {
    val clips by app.repo.clips.collectAsStateWithLifecycle()
    val watch by app.repo.watchStatus.collectAsStateWithLifecycle()
    val sync by app.syncState.state.collectAsStateWithLifecycle()
    val asrMessage by app.transcriber.message.collectAsStateWithLifecycle()
    val transcribing by app.transcriber.busy.collectAsStateWithLifecycle()
    val progress by app.transcriber.progress.collectAsStateWithLifecycle()
    val live by app.live.state.collectAsStateWithLifecycle()
    val liveCount by app.live.active.collectAsStateWithLifecycle()
    val playingId by player.playingId.collectAsStateWithLifecycle()

    Surface(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.statusBarsPadding().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { Spacer(Modifier.height(8.dp)) }
            item {
                Text("TWatch Mic", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            if (!permissionsGranted) {
                item {
                    InfoCard("Permissions needed") {
                        Text(
                            "Bluetooth (to talk to the watch), notifications (sync progress) and microphone " +
                                "(the speech recognizer requires it, even for recorded clips).",
                        )
                        Button(onClick = actions::requestPermissions) { Text("Grant permissions") }
                    }
                }
            } else if (!associated) {
                item {
                    InfoCard("Pair your watch") {
                        Text("Wake the watch so it advertises as \"TWatchMic\", then pair it.")
                        Button(onClick = actions::pairWatch) { Text("Pair watch") }
                    }
                }
            }
            if (associated) {
                item {
                    val statusText = StatusLine.compute(
                        syncRunning = sync.running,
                        syncStatus = sync.status,
                        transcribing = transcribing,
                        progress = progress,
                        clips = clips,
                        watch = watch,
                        formatClock = ::formatClock,
                        liveActive = liveCount > 0,
                    )
                    WatchCard(watch, sync, statusText, actions)
                }
            }
            if (sync.needsRepair) {
                item {
                    InfoCard("Watch forgot its pairing - tap to re-pair") {
                        Text("The phone still has a Bluetooth bond that the watch no longer recognises.")
                        Button(onClick = actions::repairWatch) { Text("Re-pair watch") }
                    }
                }
            } else if (sync.error != null) {
                item { Text(sync.error!!, color = MaterialTheme.colorScheme.error) }
            }
            asrMessage?.let { msg -> item { InfoCard("Speech recognition") { Text(msg) } } }
            notice?.let { msg ->
                item {
                    InfoCard("Notice") {
                        Text(msg)
                        TextButton(onClick = actions::dismissNotice) { Text("Dismiss") }
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Transcripts", style = MaterialTheme.typography.titleMedium)
                    Row {
                        TextButton(onClick = actions::retranscribeAll) { Text("Re-transcribe all") }
                        TextButton(onClick = actions::importWav) { Text("Import WAV...") }
                    }
                }
            }
            live?.let { l ->
                item {
                    InfoCard(if (l.recording) "Live - recording..." else "Live - finishing...") {
                        Text(
                            l.text.ifBlank { "(listening)" },
                            color = if (l.text.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            if (clips.isEmpty()) {
                item { Text("No clips yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            items(clips, key = { it.id }) { clip ->
                ClipItem(
                    clip = clip,
                    playing = playingId == clip.id,
                    onPlay = { player.toggle(clip.id, app.repo.playbackFile(clip)) },
                    onRetry = { actions.retry(clip.id) },
                    onRetranscribe = { actions.retry(clip.id) },
                    onDelete = { actions.deleteClip(clip.id) },
                )
            }
            if (associated) {
                item {
                    TextButton(onClick = actions::unpairWatch) { Text("Unpair watch") }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun InfoCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun WatchCard(watch: WatchStatus?, sync: SyncUiState, statusText: String, actions: MainScreenActions) {
    val info = watch?.info
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Watch", style = MaterialTheme.typography.titleMedium)
            if (watch?.incompatibleProtocolVersion?.let { it != 0 } == true) {
                Text(
                    "Incompatible watch firmware (protocol v${watch.incompatibleProtocolVersion}); " +
                        "clips still sync but battery data is unavailable.",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold,
                )
            } else {
                Text(batteryLine(info), style = MaterialTheme.typography.headlineSmall)
            }
            if (info?.bufferFull == true) {
                Text(
                    "Watch buffer is full - recording is blocked until clips are synced.",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (info != null && info.pendingClips > 0) {
                Text("${info.pendingClips} clip(s) were waiting on the watch")
            }
            Text(lastSyncedLine(watch), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(statusText, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions::syncNow, enabled = !sync.running) { Text("Sync now") }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ClipItem(
    clip: ClipRecord,
    playing: Boolean,
    onPlay: () -> Unit,
    onRetry: () -> Unit,
    onRetranscribe: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    Box {
    Card(
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onPlay, onLongClick = { menuOpen = true }),
        colors = CardDefaults.cardColors(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    formatTime(clip.recordedAtUnix) + (if (clip.isImported) "  (imported)" else ""),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    (if (playing) "Stop  " else "Play  ") + formatDuration(clip.durationMs),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            latencyText(clip)?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when (clip.status) {
                TranscriptionStatus.DONE ->
                    Text(clip.transcript.ifBlank { "(no speech detected)" })
                TranscriptionStatus.NO_SPEECH ->
                    Text("No speech detected", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TranscriptionStatus.TRANSCRIBING ->
                    Text("Transcribing...", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TranscriptionStatus.QUEUED -> {
                    Text(
                        clip.error ?: "Waiting to be transcribed...",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (clip.error != null) OutlinedButton(onClick = onRetry) { Text("Retry") }
                }
                TranscriptionStatus.FAILED -> {
                    Text(
                        "Transcription failed: ${clip.error ?: "unknown error"}",
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(onClick = onRetry) { Text("Retry") }
                }
            }
        }
    }
    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
        DropdownMenuItem(text = { Text("Re-transcribe") }, onClick = { menuOpen = false; onRetranscribe() })
        DropdownMenuItem(text = { Text("Delete") }, onClick = { menuOpen = false; confirmDelete = true })
    }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this clip?") },
            text = { Text("The recording and its transcript will be removed from this phone. This cannot be undone.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

// ---- formatting helpers -----------------------------------------------------------------------------------

/** "transcript ready 1.8 s after recording ended" (live clips) / "... after transfer ended" (batch), if measured. */
internal fun latencyText(clip: ClipRecord): String? {
    val ms = clip.timings.transcriptAfterEndMs ?: return null
    if (clip.status != TranscriptionStatus.DONE && clip.status != TranscriptionStatus.NO_SPEECH) return null
    val secs = String.format(Locale.US, "%.1f", ms / 1000.0)
    return if (clip.timings.live) {
        "transcript ready $secs s after recording ended (live)"
    } else {
        "transcript ready $secs s after the clip finished transferring"
    }
}

internal fun batteryLine(info: WatchInfo?): String {
    if (info == null) return "Battery: unknown (not synced yet)"
    val pct = info.batteryPercent?.let { "$it%" } ?: "?%"
    val volts = if (info.batteryMv > 0) String.format(Locale.US, " - %.2f V", info.batteryMv / 1000.0) else ""
    val charging = when {
        info.charging -> " - charging"
        info.usbPowerPresent -> " - USB power"
        else -> ""
    }
    return "Battery $pct$volts$charging"
}

private fun lastSyncedLine(watch: WatchStatus?): String {
    val t = watch?.lastSyncUnix ?: 0
    if (t <= 0) return "Never synced"
    val rel = DateUtils.getRelativeTimeSpanString(t * 1000, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
    return "Last synced $rel"
}

private fun formatClock(unix: Long): String =
    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(unix * 1000))

private fun formatTime(unix: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(unix * 1000))

internal fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}
