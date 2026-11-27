package dev.twatch.mic.ui

import dev.twatch.mic.asr.TranscriptionProgress
import dev.twatch.mic.data.ClipRecord
import dev.twatch.mic.data.TranscriptionStatus
import dev.twatch.mic.data.WatchStatus

/**
 * The one-line status under the watch card. It is *computed* from live state plus the repository every time it is
 * shown, never remembered, so a stopped service or a restarted process can't leave a stale "Transcribing..." behind.
 * Pure (no Android classes) so it is unit-tested.
 */
object StatusLine {
    fun compute(
        syncRunning: Boolean,
        syncStatus: String,
        transcribing: Boolean,
        progress: TranscriptionProgress,
        clips: List<ClipRecord>,
        watch: WatchStatus?,
        liveActive: Boolean = false,
        formatClock: (Long) -> String,
    ): String {
        // 1. A transfer is in progress right now.
        if (syncRunning) return "Syncing: $syncStatus"

        val unfinished = clips.count {
            it.status == TranscriptionStatus.QUEUED || it.status == TranscriptionStatus.TRANSCRIBING
        }
        // 1b. A live clip is being recorded / transcribed as it arrives.
        if (liveActive) return "Transcribing live"
        // 2. The transcriber is actually working.
        if (transcribing) {
            return if (progress.total > 0) {
                "Transcribing ${minOf(progress.done + 1, progress.total)} of ${progress.total}"
            } else {
                "Transcribing $unfinished clip${if (unfinished == 1) "" else "s"}"
            }
        }
        // 3. Clips are still waiting but nothing is working on them (e.g. missing microphone permission).
        if (unfinished > 0) {
            return "$unfinished clip${if (unfinished == 1) "" else "s"} waiting to be transcribed"
        }
        // 4. Idle.
        val last = watch?.lastSyncUnix ?: 0
        if (last <= 0) return "Idle - never synced"
        val n = watch?.lastSyncClips ?: 0
        return "Idle - last synced ${formatClock(last)} ($n clip${if (n == 1) "" else "s"})"
    }
}
