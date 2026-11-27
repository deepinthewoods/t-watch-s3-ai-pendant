package dev.twatch.mic.ui

import dev.twatch.mic.asr.TranscriptionProgress
import dev.twatch.mic.data.ClipRecord
import dev.twatch.mic.data.TranscriptionStatus
import dev.twatch.mic.data.WatchStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class StatusLineTest {
    private fun clip(id: String, status: TranscriptionStatus) = ClipRecord(
        id = id, watchSeq = 1, recordedAtUnix = 0, receivedAtUnix = 0, durationMs = 1000, sampleRate = 16000,
        fileName = "$id.wav", status = status,
    )

    private val watch = WatchStatus(info = null, infoReceivedAtUnix = 0, lastSyncUnix = 1_800_000_000L, lastSyncClips = 3)

    private fun line(
        running: Boolean = false,
        status: String = "Transferring clips...",
        transcribing: Boolean = false,
        progress: TranscriptionProgress = TranscriptionProgress(),
        clips: List<ClipRecord> = emptyList(),
        w: WatchStatus? = watch,
    ) = StatusLine.compute(running, status, transcribing, progress, clips, w) { "14:32" }

    @Test fun transferInProgressShowsSyncStatus() {
        assertEquals("Syncing: Receiving clip 4 (40%)", line(running = true, status = "Receiving clip 4 (40%)"))
    }

    @Test fun transcribingShowsKOfN() {
        val clips = listOf(clip("a", TranscriptionStatus.TRANSCRIBING), clip("b", TranscriptionStatus.QUEUED), clip("c", TranscriptionStatus.DONE))
        assertEquals("Transcribing 1 of 2", line(transcribing = true, progress = TranscriptionProgress(0, 2), clips = clips))
        assertEquals("Transcribing 2 of 2", line(transcribing = true, progress = TranscriptionProgress(1, 2), clips = clips))
        // never "3 of 2"
        assertEquals("Transcribing 2 of 2", line(transcribing = true, progress = TranscriptionProgress(5, 2), clips = clips))
    }

    @Test fun transcribingWithoutProgressFallsBackToTheRepositoryCount() {
        val clips = listOf(clip("a", TranscriptionStatus.QUEUED))
        assertEquals("Transcribing 1 clip", line(transcribing = true, clips = clips))
    }

    @Test fun drainedQueueShowsIdleWithLastSync() {
        // every clip terminal, transcriber idle: the old "Transcribing..." text must be gone
        val clips = listOf(clip("a", TranscriptionStatus.DONE), clip("b", TranscriptionStatus.NO_SPEECH), clip("c", TranscriptionStatus.FAILED))
        assertEquals("Idle - last synced 14:32 (3 clips)", line(clips = clips))
    }

    @Test fun idleOnAppOpenIsComputedFromTheRepositoryNotFromMemory() {
        // fresh process: no service state, transcriber idle, nothing unfinished
        assertEquals("Idle - last synced 14:32 (3 clips)", line(status = "Transcribing clips...", clips = listOf(clip("a", TranscriptionStatus.DONE))))
    }

    @Test fun singularClip() {
        assertEquals("Idle - last synced 14:32 (1 clip)", line(w = watch.copy(lastSyncClips = 1)))
    }

    @Test fun neverSynced() {
        assertEquals("Idle - never synced", line(w = null))
        assertEquals("Idle - never synced", line(w = watch.copy(lastSyncUnix = 0)))
    }

    @Test fun waitingClipsWhileTranscriberIdle() {
        val clips = listOf(clip("a", TranscriptionStatus.QUEUED), clip("b", TranscriptionStatus.QUEUED))
        assertEquals("2 clips waiting to be transcribed", line(clips = clips))
    }

    @Test fun liveTranscriptionShowsUpInTheStatusLine() {
        assertEquals(
            "Transcribing live",
            StatusLine.compute(false, "Idle", false, TranscriptionProgress(), emptyList(), watch, liveActive = true) { "14:32" },
        )
        // a transfer in progress still wins
        assertEquals(
            "Syncing: Receiving live clip 5 (3 s)",
            StatusLine.compute(true, "Receiving live clip 5 (3 s)", false, TranscriptionProgress(), emptyList(), watch, liveActive = true) { "14:32" },
        )
    }

    @Test fun latencyTextForLiveAndBatchClips() {
        val live = clip("a", TranscriptionStatus.DONE).copy(
            timings = dev.twatch.mic.data.ClipTimings(live = true, endMs = 10_000, transcriptMs = 11_800),
        )
        assertEquals("transcript ready 1.8 s after recording ended (live)", latencyText(live))
        val batch = live.copy(timings = live.timings.copy(live = false))
        assertEquals("transcript ready 1.8 s after the clip finished transferring", latencyText(batch))
        assertEquals(null, latencyText(live.copy(timings = dev.twatch.mic.data.ClipTimings())))
        assertEquals(null, latencyText(live.copy(status = TranscriptionStatus.TRANSCRIBING)))
    }
}
